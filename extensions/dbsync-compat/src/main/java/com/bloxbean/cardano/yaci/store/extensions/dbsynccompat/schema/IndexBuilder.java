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
                    for (String table : tablesLackingExpressionStatistics(yaci)) {
                        log.info("dbsync-compat: gathering statistics of {}.{} for its expression indexes", yaci, table);
                        st.execute("ANALYZE " + yaci + "." + SchemaInstaller.requireSafe(table, "table name"));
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

    /**
     * True only when every index named in indexes.sql exists and is valid, and every expression index on a table that
     * has rows has its statistics (an install whose indexes were built before this builder gathered them gets them on
     * the next {@link #buildMissing()}).
     */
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
            return valid == expectedNames.size() && tablesLackingExpressionStatistics(yaci).isEmpty();
        } catch (SQLException | RuntimeException e) {
            log.warn("dbsync-compat index readiness check failed: {}", e.toString());
            return false;
        }
    }

    /**
     * yaci's tables with a valid cx_* expression index that has no statistics. The planner estimates a lookup by an
     * indexed expression (tx.id = x, block.block_no = n) from the index's own statistics, which only ANALYZE gathers;
     * autovacuum analyzes a table again only after a tenth of it changed, so an index built after its last run has none,
     * and the planner then takes 1 row in 200 per value: a join on tx.id looks so costly that walking the chain from the
     * tip wins. Read through pg_stats, which shows them to the indexes' owner (this builder). A table ANALYZE found
     * empty (reltuples 0) has nothing to gather.
     */
    private List<String> tablesLackingExpressionStatistics(String yaci) {
        return new JdbcTemplate(dataSource).queryForList("""
                select distinct t.relname from pg_index i
                join pg_class c on c.oid = i.indexrelid
                join pg_class t on t.oid = i.indrelid
                join pg_namespace n on n.oid = c.relnamespace
                where n.nspname = ? and c.relname = any (?) and i.indisvalid and i.indexprs is not null
                  and t.reltuples <> 0
                  and not exists (select 1 from pg_stats s where s.schemaname = n.nspname and s.tablename = c.relname)
                order by 1""", String.class, yaci, expectedNames.toArray(new String[0]));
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
