package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema;

import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.DbSyncCompatProperties;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.YaciSparseColumns;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The views and the worker take every tx_index from yaci's transaction row and every datum's slot from the
 * transaction that created it, so yaci's sparse columns (address_utxo.tx_index, transaction_metadata.tx_index,
 * assets.tx_index, datum.slot: added without a backfill) do not matter; transaction.tx_index (outside genesis) and
 * datum.created_at_tx do.
 */
@Testcontainers(disabledWithoutDocker = true)
class YaciPreconditionsPostgresIT {

    private static final String YACI_SCHEMA = "yaci_store";

    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16");

    private DriverManagerDataSource yaciDs;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() throws Exception {
        JdbcTemplate admin = new JdbcTemplate(new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword()));
        admin.execute("drop schema if exists cexplorer cascade");
        admin.execute("drop schema if exists " + YACI_SCHEMA + " cascade");
        admin.execute("create schema " + YACI_SCHEMA);
        String sep = PG.getJdbcUrl().contains("?") ? "&" : "?";
        yaciDs = new DriverManagerDataSource(PG.getJdbcUrl() + sep + "currentSchema=" + YACI_SCHEMA,
                PG.getUsername(), PG.getPassword());
        try (Connection c = yaciDs.getConnection()) {
            ScriptUtils.executeSqlScript(c, new ClassPathResource("yaci-tables.sql"));
        }
        new SchemaInstaller(yaciDs, new DbSyncCompatProperties()).install();
        try (Connection c = yaciDs.getConnection()) {
            ScriptUtils.executeSqlScript(c, new ClassPathResource("seed-chain.sql"));
        }
        jdbc = new JdbcTemplate(yaciDs);
        jdbc.update("insert into transaction_metadata (id, slot, tx_hash, label, body, block, tx_index) "
                + "values (gen_random_uuid(), 20, ?, '674', '{}', 2, 0)", "11".repeat(32));
        // a genesis transaction: block -1, no tx_index, by design
        jdbc.update("insert into transaction (tx_hash, block, tx_index, slot) values (?, -1, null, 0)", "9a".repeat(32));
        assertThat(new IndexBuilder(yaciDs).buildMissing()).isTrue();
    }

    @Test
    void cleanTablesPass() {
        assertThatCode(() -> new YaciPreconditions(yaciDs).require()).doesNotThrowAnyException();
    }

    @Test
    void yacisSparseColumnsDoNotMatter() {
        YaciSparseColumns.nullOut(jdbc);

        assertThatCode(() -> new YaciPreconditions(yaciDs).require()).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "update transaction set tx_index = null where block = 5                | transaction.tx_index | backfill",
            "update datum set created_at_tx = null where hash = repeat('d7', 32)   | datum.created_at_tx  | re-sync"})
    void aNullColumnFailsWithTheTableAndColumnAndTheRemedy(String makeNull, String column, String remedy) {
        jdbc.update(makeNull);

        assertThatThrownBy(() -> new YaciPreconditions(yaciDs).require())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(column)
                .hasMessageContaining(remedy);
    }

    /** The checks read the cx_* indexes the views and the worker use, not the whole table. */
    @Test
    void checksUseTheCxIndexes() throws Exception {
        try (Connection c = yaciDs.getConnection()) {
            JdbcTemplate one = new JdbcTemplate(new SingleConnectionDataSource(c, true));
            one.execute("set enable_seqscan = off");
            assertThat(String.join("\n", one.queryForList("explain " + YaciPreconditions.TX_INDEX_CHECK, String.class)))
                    .contains("cx_tx_id");
            assertThat(String.join("\n", one.queryForList("explain " + YaciPreconditions.DATUM_TX_CHECK, String.class)))
                    .contains("cx_datum_created_at_tx");
        }
    }
}
