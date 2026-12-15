package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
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

    /**
     * The planner estimates a lookup by an indexed expression (tx.id = x) from the index's own statistics, which only
     * ANALYZE gathers: without them it takes one in 200 rows per value and walks the chain instead. A build gathers
     * them for the tables whose expression indexes have none, whatever autovacuum has done.
     */
    @Test
    void gathersTheStatisticsOfTheExpressionIndexes() {
        jdbc.update("insert into block (hash, number, slot, epoch, era) select lpad(to_hex(n), 64, '0'), n, n * 20, n / 100, 6 "
                + "from generate_series(1, 2000) n");
        jdbc.update("insert into transaction (tx_hash, block, tx_index, slot) select md5('t' || n) || md5('u' || n), n, 0, n * 20 "
                + "from generate_series(1, 2000) n");
        jdbc.update("insert into datum (hash, datum, created_at_tx) select md5('d' || n) || md5('e' || n), 'd87980', "
                + "md5('t' || n) || md5('u' || n) from generate_series(1, 100) n");
        jdbc.execute("analyze");

        assertThat(builder.buildMissing()).isTrue();

        assertThat(jdbc.queryForList("select tablename from pg_stats where schemaname = ? and tablename like 'cx\\_%'",
                String.class, YACI_SCHEMA)).contains("cx_block_no", "cx_block_hash", "cx_tx_id", "cx_tx_hash");
        assertThat(builder.ready()).isTrue();

        // an install whose indexes exist without statistics (built before this builder gathered them) is not ready,
        // and the next build gathers them
        jdbc.update("delete from pg_statistic where starelid = '" + YACI_SCHEMA + ".cx_tx_id'::regclass");
        assertThat(builder.ready()).isFalse();
        assertThat(builder.buildMissing()).isTrue();
        assertThat(jdbc.queryForObject("select count(*) from pg_stats where schemaname = ? and tablename = 'cx_tx_id'",
                Integer.class, YACI_SCHEMA)).isPositive();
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
