package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema;

import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Builds the expression indexes the views rely on, on yaci-store's tables. They are created with
 * {@code CREATE INDEX CONCURRENTLY}, which cannot run inside a transaction, so every statement gets a plain
 * autocommit connection. Call {@link #buildMissing()} from a background worker, never from yaci's write path.
 */
@Slf4j
public class IndexBuilder {

    static final String RESOURCE = "db/dbsync-compat/indexes.sql";
    private static final Pattern INDEX_NAME = Pattern.compile("INDEX\\s+CONCURRENTLY\\s+IF\\s+NOT\\s+EXISTS\\s+(\\w+)",
            Pattern.CASE_INSENSITIVE);

    private final DataSource dataSource;
    private final List<String> statements;
    private final List<String> expectedNames;

    public IndexBuilder(DataSource dataSource) {
        this.dataSource = dataSource;
        this.statements = loadStatements();
        this.expectedNames = statements.stream().map(IndexBuilder::indexName).toList();
    }

    /**
     * Drops any invalid {@code cx_*} index (a build that was interrupted leaves one behind), then runs every
     * statement; {@code IF NOT EXISTS} makes the ones already present and valid a no-op.
     *
     * @return true when every index is present and valid afterwards; false when a build failed (logged)
     */
    public boolean buildMissing() {
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(true);
            String yaci = yaciSchema(c);
            try (Statement st = c.createStatement()) {
                st.execute("SET statement_timeout = 0");
                try {
                    for (String invalid : invalidIndexes(yaci)) {
                        log.warn("Dropping invalid index {}.{} before rebuilding it", yaci, invalid);
                        st.execute("DROP INDEX CONCURRENTLY IF EXISTS " + yaci + "." + SchemaInstaller.requireSafe(invalid, "index name"));
                    }
                    for (String statement : statements) {
                        log.info("dbsync-compat index: {}", indexName(statement));
                        st.execute(statement.replace("${yaci}", yaci));
                    }
                } finally {
                    st.execute("RESET statement_timeout");
                }
            }
        } catch (SQLException | RuntimeException e) {
            log.warn("dbsync-compat index build failed, will retry: {}", e.toString());
            return false;
        }
        return ready();
    }

    /** True only when every index named in indexes.sql exists and is valid. */
    public boolean ready() {
        try (Connection c = dataSource.getConnection()) {
            String yaci = yaciSchema(c);
            int valid = 0;
            try (var ps = c.prepareStatement("""
                    select count(*) from pg_index i
                    join pg_class c on c.oid = i.indexrelid
                    join pg_namespace n on n.oid = c.relnamespace
                    where n.nspname = ? and i.indisvalid and c.relname = any (?)""")) {
                ps.setString(1, yaci);
                ps.setArray(2, c.createArrayOf("text", expectedNames.toArray()));
                try (var rs = ps.executeQuery()) {
                    rs.next();
                    valid = rs.getInt(1);
                }
            }
            return valid == expectedNames.size();
        } catch (SQLException | RuntimeException e) {
            log.warn("dbsync-compat index readiness check failed: {}", e.toString());
            return false;
        }
    }

    private List<String> invalidIndexes(String yaci) {
        return new JdbcTemplate(dataSource).queryForList("""
                select c.relname from pg_index i
                join pg_class c on c.oid = i.indexrelid
                join pg_namespace n on n.oid = c.relnamespace
                where n.nspname = ? and c.relname like 'cx\\_%' and not i.indisvalid""", String.class, yaci);
    }

    private static String yaciSchema(Connection c) throws SQLException {
        try (Statement st = c.createStatement(); var rs = st.executeQuery("SELECT current_schema()")) {
            rs.next();
            return SchemaInstaller.requireSafe(rs.getString(1), "the datasource's current schema");
        }
    }

    private static String indexName(String statement) {
        Matcher m = INDEX_NAME.matcher(statement);
        if (!m.find()) {
            throw new IllegalStateException("No index name in statement: " + statement);
        }
        return m.group(1);
    }

    private static List<String> loadStatements() {
        try (var in = new ClassPathResource(RESOURCE).getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).lines()
                    .map(String::strip)
                    .filter(l -> !l.isEmpty() && !l.startsWith("--"))
                    .map(l -> l.endsWith(";") ? l.substring(0, l.length() - 1) : l)
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + RESOURCE, e);
        }
    }
}
