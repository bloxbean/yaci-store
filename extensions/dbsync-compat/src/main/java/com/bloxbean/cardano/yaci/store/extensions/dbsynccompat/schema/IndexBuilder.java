package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema;

import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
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

    /** What {@link #gatherStatistics()} reached. */
    public enum StatisticsState {
        /** {@link #gatherStatistics()} has not run yet. */
        UNKNOWN,
        /** Every valid expression index has its statistics. */
        PRESENT,
        /** An ANALYZE gave up waiting for a lock; a later call tries again. */
        PENDING,
        /** The datasource's role does not own the tables, so the statistics can be neither read nor gathered. */
        NOT_OWNER,
        /** Gathering failed, or the statistics were still missing afterwards; not retried until the next start. */
        FAILED
    }

    static final long DEFAULT_LOCK_TIMEOUT_MS = 5000;
    static final Duration DEFAULT_STATISTICS_RETRY = Duration.ofMinutes(1);
    private static final String LOCK_NOT_AVAILABLE = "55P03";

    private final Duration lockTimeout;
    private final Duration statisticsRetry;
    private volatile StatisticsState statisticsState = StatisticsState.UNKNOWN;
    private volatile String statisticsDetail;
    private long nextStatisticsAttempt;
    private final DataSource dataSource;
    private final List<String> statements;
    private final List<String> expectedNames;

    /**
     * Creates a builder with the default lock timeout (5 seconds) and statistics retry interval (1 minute).
     *
     * @param dataSource yaci's data source; its current schema is the one the indexes are built in
     */
    public IndexBuilder(DataSource dataSource) {
        this(dataSource, Duration.ofMillis(DEFAULT_LOCK_TIMEOUT_MS), DEFAULT_STATISTICS_RETRY);
    }

    IndexBuilder(DataSource dataSource, Duration lockTimeout, Duration statisticsRetry) {
        this.lockTimeout = lockTimeout;
        this.statisticsRetry = statisticsRetry;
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
    // Identifiers cannot be bound parameters. Every one concatenated here is SchemaInstaller.requireSafe-checked
    // (^[a-z_][a-z0-9_]{0,62}$) or comes from this module's own create-indexes resource.
    @SuppressWarnings("java:S2077")
    public boolean buildMissing() {
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(true);
            String yaci = yaciSchema(c);
            try (Statement st = c.createStatement()) {
                st.execute("SET statement_timeout = 0");
                try {
                    for (String invalid : invalidIndexes(c, yaci)) {
                        log.warn("Dropping invalid index {}.{} before rebuilding it", yaci, invalid);
                        st.execute("DROP INDEX CONCURRENTLY IF EXISTS " + yaci + "." + SchemaInstaller.requireSafe(invalid, "index name"));
                    }
                    for (String statement : statements) {
                        log.info("dbsync-compat index: {}", indexName(statement));
                        // The statement is this module's own create-indexes resource, and yaci is the datasource's
                        // current schema after SchemaInstaller.requireSafe: no request or configured text reaches it.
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

    /**
     * True when every index named in indexes.sql exists and is valid. Their statistics do not count: see
     * {@link #gatherStatistics()}.
     *
     * @return false also when the check itself fails (logged)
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
            return valid == expectedNames.size();
        } catch (SQLException | RuntimeException e) {
            log.warn("dbsync-compat index readiness check failed: {}", e.toString());
            return false;
        }
    }

    /**
     * Gathers the statistics of the cx_* expression indexes once: ANALYZE of each of yaci's tables whose valid
     * expression index has none. The planner estimates a lookup by an indexed expression (tx.id = x) from the index's
     * own statistics, which only ANALYZE gathers; autovacuum analyzes a table again only after a tenth of it changed,
     * so an index built after its last run has none. They are hygiene for other readers' estimates: the consumer's
     * plans do not depend on them (it runs with enable_incremental_sort off, see the README), and readiness never
     * waits on them.
     *
     * <p>Each ANALYZE runs in its own transaction with {@code SET LOCAL lock_timeout} ({@value #DEFAULT_LOCK_TIMEOUT_MS}
     * ms by default): when a conflicting lock is held elsewhere it gives up, the state is {@link StatisticsState#PENDING}
     * and a later call tries again once the retry interval has passed. pg_stats shows an index's expression
     * statistics only to its owner and Postgres skips ANALYZE of a table the role does not own, so a builder that does
     * not own the tables reports {@link StatisticsState#NOT_OWNER} and never tries again; any other failure reports
     * {@link StatisticsState#FAILED} and is not retried until the next start. Never throws.
     *
     * @return the state afterwards
     */
    // Identifiers cannot be bound parameters. Every one concatenated here is SchemaInstaller.requireSafe-checked
    // (^[a-z_][a-z0-9_]{0,62}$) or comes from this module's own create-indexes resource.
    @SuppressWarnings("java:S2077")
    public synchronized StatisticsState gatherStatistics() {
        StatisticsState state = statisticsState;
        if (state == StatisticsState.PRESENT || state == StatisticsState.NOT_OWNER || state == StatisticsState.FAILED
                || (state == StatisticsState.PENDING && System.nanoTime() < nextStatisticsAttempt)) {
            return state;
        }
        try (Connection c = dataSource.getConnection()) {
            String yaci = yaciSchema(c);
            List<String> notOwned = tablesNotOwned(c, yaci, expectedNames);
            if (!notOwned.isEmpty()) {
                return statistics(StatisticsState.NOT_OWNER, "the datasource's role does not own " + yaci + "."
                        + String.join(", " + yaci + ".", notOwned) + ", so it can neither read nor gather the statistics"
                        + " of their cx_* expression indexes; run ANALYZE on them as their owner");
            }
            List<String> lacking = tablesLackingExpressionStatistics(c, yaci, expectedNames);
            if (lacking.isEmpty()) {
                return statistics(StatisticsState.PRESENT, null);
            }
            c.setAutoCommit(false);
            try {
                for (String table : lacking) {
                    log.info("dbsync-compat: gathering statistics of {}.{} for its expression indexes", yaci, table);
                    try (Statement st = c.createStatement();
                         PreparedStatement lockTimeoutSetting = c.prepareStatement("SELECT set_config('lock_timeout', ?, true)")) {
                        lockTimeoutSetting.setString(1, lockTimeout.toMillis() + "ms");
                        lockTimeoutSetting.execute();
                        st.execute("SET LOCAL statement_timeout = 0");
                        st.execute("ANALYZE " + yaci + "." + SchemaInstaller.requireSafe(table, "table name"));
                        c.commit();
                    } catch (SQLException e) {
                        c.rollback();
                        if (LOCK_NOT_AVAILABLE.equals(e.getSQLState())) {
                            nextStatisticsAttempt = System.nanoTime() + statisticsRetry.toNanos();
                            return statistics(StatisticsState.PENDING, "ANALYZE " + yaci + "." + table + " waited "
                                    + lockTimeout.toMillis() + " ms for a lock held elsewhere; trying again later");
                        }
                        throw e;
                    }
                }
            } finally {
                c.setAutoCommit(true); // a pool hands this connection to yaci's own work next
            }
            lacking = tablesLackingExpressionStatistics(c, yaci, expectedNames);
            return lacking.isEmpty() ? statistics(StatisticsState.PRESENT, null)
                    : statistics(StatisticsState.FAILED, "ANALYZE ran, but " + String.join(", ", lacking)
                    + " still show no statistics of their cx_* expression indexes");
        } catch (SQLException | RuntimeException e) {
            return statistics(StatisticsState.FAILED, "gathering the statistics of the cx_* expression indexes failed: " + e);
        }
    }

    /**
     * The state {@link #gatherStatistics()} last reached; {@link StatisticsState#UNKNOWN} before its first call.
     *
     * @return the last state
     */
    public StatisticsState statisticsState() {
        return statisticsState;
    }

    /**
     * Why the statistics are not {@link StatisticsState#PRESENT}, or null.
     *
     * @return the detail of the last state, or null when there is none
     */
    public String statisticsDetail() {
        return statisticsDetail;
    }

    private StatisticsState statistics(StatisticsState state, String detail) {
        if (state != statisticsState || !java.util.Objects.equals(detail, statisticsDetail)) {
            if (state == StatisticsState.PRESENT) {
                log.info("dbsync-compat: the cx_* expression indexes have their statistics");
            } else {
                log.warn("dbsync-compat: {}", detail);
            }
        }
        statisticsDetail = detail;
        statisticsState = state;
        return state;
    }

    /** yaci's tables with a valid cx_* expression index that the datasource's role does not own (nor is a member of). */
    private static List<String> tablesNotOwned(Connection c, String yaci, List<String> names) {
        return onConnection(c).queryForList("""
                select distinct t.relname from pg_index i
                join pg_class c on c.oid = i.indexrelid
                join pg_class t on t.oid = i.indrelid
                join pg_namespace n on n.oid = c.relnamespace
                where n.nspname = ? and c.relname = any (?) and i.indisvalid and i.indexprs is not null
                  and not pg_has_role(t.relowner, 'USAGE')
                order by 1""", String.class, yaci, names.toArray(new String[0]));
    }

    /**
     * yaci's tables with a valid cx_* expression index that has no statistics, read through pg_stats (which shows them
     * to the indexes' owner). A table ANALYZE found empty (reltuples 0) has nothing to gather.
     */
    private static List<String> tablesLackingExpressionStatistics(Connection c, String yaci, List<String> names) {
        return onConnection(c).queryForList("""
                select distinct t.relname from pg_index i
                join pg_class c on c.oid = i.indexrelid
                join pg_class t on t.oid = i.indrelid
                join pg_namespace n on n.oid = c.relnamespace
                where n.nspname = ? and c.relname = any (?) and i.indisvalid and i.indexprs is not null
                  and t.reltuples <> 0
                  and not exists (select 1 from pg_stats s where s.schemaname = n.nspname and s.tablename = c.relname)
                order by 1""", String.class, yaci, names.toArray(new String[0]));
    }

    /** A JdbcTemplate on the connection already held, so no second pooled connection is taken meanwhile. */
    private static JdbcTemplate onConnection(Connection c) {
        return new JdbcTemplate(new SingleConnectionDataSource(c, true));
    }

    private static List<String> invalidIndexes(Connection c, String yaci) {
        return onConnection(c).queryForList("""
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
