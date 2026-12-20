package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers(disabledWithoutDocker = true)
class IndexBuilderPostgresIT {

    private static final String YACI_SCHEMA = "yaci_store";

    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16");

    private DriverManagerDataSource yaciDs;
    private JdbcTemplate jdbc;
    private IndexBuilder builder;

    @BeforeEach
    void setUp() throws Exception {
        JdbcTemplate admin = new JdbcTemplate(new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword()));
        admin.execute("drop schema if exists " + YACI_SCHEMA + " cascade");
        admin.execute("create schema " + YACI_SCHEMA);

        String sep = PG.getJdbcUrl().contains("?") ? "&" : "?";
        yaciDs = new DriverManagerDataSource(PG.getJdbcUrl() + sep + "currentSchema=" + YACI_SCHEMA,
                PG.getUsername(), PG.getPassword());
        try (Connection c = yaciDs.getConnection()) {
            ScriptUtils.executeSqlScript(c, new ClassPathResource("yaci-tables.sql"));
        }
        jdbc = new JdbcTemplate(yaciDs);
        builder = new IndexBuilder(yaciDs);
    }

    private List<String> validIndexes() {
        return jdbc.queryForList("""
                select c.relname from pg_index i join pg_class c on c.oid = i.indexrelid
                join pg_namespace n on n.oid = c.relnamespace
                where n.nspname = ? and c.relname like 'cx\\_%' and i.indisvalid order by 1""", String.class, YACI_SCHEMA);
    }

    @Test
    void buildsAllIndexes() {
        assertThat(builder.ready()).isFalse();

        assertThat(builder.buildMissing()).isTrue();

        assertThat(validIndexes()).containsExactlyInAnyOrder(
                "cx_block_no", "cx_block_hash", "cx_tx_id", "cx_tx_hash", "cx_datum_created_at_tx");
        // nothing on yaci's sparse columns (address_utxo.tx_index, transaction_metadata.tx_index): ids never read them;
        // nothing on address_utxo at all: tx_out ids are stored in watched_output
        assertThat(jdbc.queryForList("select indexdef from pg_indexes where schemaname = ? and indexname like 'cx\\_%'",
                String.class, YACI_SCHEMA))
                .noneMatch(d -> d.contains("tx_index") && !d.contains(" ON " + YACI_SCHEMA + ".transaction "))
                .noneMatch(d -> d.contains(" ON " + YACI_SCHEMA + ".address_utxo "));
        assertThat(builder.ready()).isTrue();
    }

    private void seedRowsWithoutExpressionStatistics() {
        jdbc.update("insert into block (hash, number, slot, epoch, era) select lpad(to_hex(n), 64, '0'), n, n * 20, n / 100, 6 "
                + "from generate_series(1, 2000) n");
        jdbc.update("insert into transaction (tx_hash, block, tx_index, slot) select md5('t' || n) || md5('u' || n), n, 0, n * 20 "
                + "from generate_series(1, 2000) n");
        jdbc.update("insert into datum (hash, datum, created_at_tx) select md5('d' || n) || md5('e' || n), 'd87980', "
                + "md5('t' || n) || md5('u' || n) from generate_series(1, 100) n");
        jdbc.execute("analyze"); // as autovacuum does on a running yaci: before the cx_* indexes exist
    }

    private int expressionStatistics(String index) {
        return jdbc.queryForObject("select count(*) from pg_stats where schemaname = ? and tablename = ?", Integer.class,
                YACI_SCHEMA, index);
    }

    /**
     * Statistics of the expression indexes (ANALYZE gathers them; autovacuum does again only after a tenth of a table
     * changed) are hygiene: readiness never waits on them, and {@link IndexBuilder#gatherStatistics()} gathers them
     * once for the tables whose expression indexes have none.
     */
    @Test
    void gathersTheStatisticsOfTheExpressionIndexesWithoutGatingReadiness() {
        seedRowsWithoutExpressionStatistics();
        assertThat(builder.statisticsState()).isEqualTo(IndexBuilder.StatisticsState.UNKNOWN);

        assertThat(builder.buildMissing()).isTrue();
        assertThat(builder.ready()).isTrue();
        assertThat(expressionStatistics("cx_tx_id")).isZero();

        assertThat(builder.gatherStatistics()).isEqualTo(IndexBuilder.StatisticsState.PRESENT);
        assertThat(jdbc.queryForList("select tablename from pg_stats where schemaname = ? and tablename like 'cx\\_%'",
                String.class, YACI_SCHEMA)).contains("cx_block_no", "cx_block_hash", "cx_tx_id", "cx_tx_hash");

        // statistics lost later leave the indexes ready
        jdbc.update("delete from pg_statistic where starelid = '" + YACI_SCHEMA + ".cx_tx_id'::regclass");
        assertThat(builder.ready()).isTrue();
    }

    /**
     * ANALYZE waits for a lock that conflicts with its SHARE UPDATE EXCLUSIVE (a VACUUM, an index build, a DDL) at most
     * the lock timeout, in its own transaction; it then gives up, reports PENDING and is tried again on a later call
     * once the retry interval has passed, never holding the worker meanwhile.
     */
    @Test
    void statisticsWaitForALockAtMostTheLockTimeoutAndAreRetriedLater() throws Exception {
        seedRowsWithoutExpressionStatistics();
        IndexBuilder quick = new IndexBuilder(yaciDs, Duration.ofMillis(500), Duration.ofSeconds(2));
        assertThat(quick.buildMissing()).isTrue();

        try (Connection holder = yaciDs.getConnection()) {
            holder.setAutoCommit(false);
            holder.createStatement().execute("lock table transaction in share update exclusive mode");
            long start = System.nanoTime();
            assertThat(quick.gatherStatistics()).isEqualTo(IndexBuilder.StatisticsState.PENDING);
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
            holder.rollback();
        }
        // not due yet: no attempt
        assertThat(quick.gatherStatistics()).isEqualTo(IndexBuilder.StatisticsState.PENDING);
        assertThat(expressionStatistics("cx_tx_id")).isZero();

        Thread.sleep(2100);
        assertThat(quick.gatherStatistics()).isEqualTo(IndexBuilder.StatisticsState.PRESENT);
        assertThat(expressionStatistics("cx_tx_id")).isPositive();
    }

    /**
     * gatherStatistics holds one connection at a time and hands it back in autocommit, on every path (a pool reuses it
     * for yaci's own work).
     */
    @Test
    void statisticsUseOneConnectionAndHandItBackInAutocommit() throws Exception {
        seedRowsWithoutExpressionStatistics();
        assertThat(builder.buildMissing()).isTrue();
        AtomicInteger open = new AtomicInteger();
        AtomicInteger maxOpen = new AtomicInteger();
        List<Boolean> autoCommitOnClose = new CopyOnWriteArrayList<>();
        DataSource tracking = new DelegatingDataSource(yaciDs) {
            @Override
            public Connection getConnection() throws SQLException {
                Connection target = super.getConnection();
                maxOpen.accumulateAndGet(open.incrementAndGet(), Math::max);
                return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Connection.class},
                        (proxy, method, args) -> {
                            if (method.getName().equals("close")) {
                                autoCommitOnClose.add(target.getAutoCommit());
                                open.decrementAndGet();
                            }
                            try {
                                return method.invoke(target, args);
                            } catch (InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });
            }
        };
        IndexBuilder quick = new IndexBuilder(tracking, Duration.ofMillis(300), Duration.ZERO);

        try (Connection holder = yaciDs.getConnection()) {
            holder.setAutoCommit(false);
            holder.createStatement().execute("lock table transaction in share update exclusive mode");
            assertThat(quick.gatherStatistics()).isEqualTo(IndexBuilder.StatisticsState.PENDING);
            holder.rollback();
        }
        assertThat(quick.gatherStatistics()).isEqualTo(IndexBuilder.StatisticsState.PRESENT);

        assertThat(maxOpen.get()).isEqualTo(1);
        assertThat(autoCommitOnClose).isNotEmpty().containsOnly(true);
    }

    /**
     * buildMissing does its work, invalid-index lookup included, on the one connection it holds: the worker lock holds
     * another, so a third would stall a two-connection pool.
     */
    @Test
    void buildUsesOneConnection() throws Exception {
        AtomicInteger open = new AtomicInteger();
        AtomicInteger maxOpen = new AtomicInteger();
        DataSource tracking = new DelegatingDataSource(yaciDs) {
            @Override
            public Connection getConnection() throws SQLException {
                Connection target = super.getConnection();
                maxOpen.accumulateAndGet(open.incrementAndGet(), Math::max);
                return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Connection.class},
                        (proxy, method, args) -> {
                            if (method.getName().equals("close")) {
                                open.decrementAndGet();
                            }
                            try {
                                return method.invoke(target, args);
                            } catch (InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });
            }
        };

        assertThat(new IndexBuilder(tracking).buildMissing()).isTrue();

        assertThat(maxOpen.get()).isEqualTo(1);
    }

    /**
     * pg_stats shows an index's expression statistics only to its owner, and Postgres skips ANALYZE of a table the role
     * does not own with a WARNING. A builder that does not own the cx_* indexes reports NOT_OWNER once and never
     * tries again; its indexes are still ready.
     */
    @Test
    void aBuilderThatDoesNotOwnTheIndexesNeverRetriesTheirStatistics() {
        seedRowsWithoutExpressionStatistics();
        assertThat(builder.buildMissing()).isTrue();
        JdbcTemplate admin = new JdbcTemplate(new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword()));
        admin.execute("drop role if exists cx_reader");
        admin.execute("create role cx_reader login password 'reader'");
        admin.execute("grant usage on schema " + YACI_SCHEMA + " to cx_reader");
        admin.execute("grant select on all tables in schema " + YACI_SCHEMA + " to cx_reader");
        String sep = PG.getJdbcUrl().contains("?") ? "&" : "?";
        IndexBuilder reader = new IndexBuilder(new DriverManagerDataSource(
                PG.getJdbcUrl() + sep + "currentSchema=" + YACI_SCHEMA, "cx_reader", "reader"));

        assertThat(reader.ready()).isTrue();
        assertThat(reader.gatherStatistics()).isEqualTo(IndexBuilder.StatisticsState.NOT_OWNER);
        assertThat(reader.gatherStatistics()).isEqualTo(IndexBuilder.StatisticsState.NOT_OWNER);
        assertThat(reader.statisticsDetail()).contains("transaction");
        assertThat(expressionStatistics("cx_tx_id")).isZero();
    }

    @Test
    void buildIsIdempotent() {
        assertThat(builder.buildMissing()).isTrue();
        assertThat(builder.buildMissing()).isTrue();
        assertThat(validIndexes()).hasSize(5);
    }

    @Test
    void rebuildsInvalidIndex() {
        assertThat(builder.buildMissing()).isTrue();
        jdbc.update("update pg_index set indisvalid = false where indexrelid = '" + YACI_SCHEMA + ".cx_block_no'::regclass");
        assertThat(builder.ready()).isFalse();
        assertThat(validIndexes()).doesNotContain("cx_block_no");

        assertThat(builder.buildMissing()).isTrue();

        assertThat(validIndexes()).contains("cx_block_no");
        assertThat(builder.ready()).isTrue();
    }
}
