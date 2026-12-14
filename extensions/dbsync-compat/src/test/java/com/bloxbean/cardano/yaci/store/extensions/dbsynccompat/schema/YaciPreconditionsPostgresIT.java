package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema;

import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.DbSyncCompatProperties;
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
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * yaci added address_utxo.tx_index, transaction.tx_index, transaction_metadata.tx_index and datum.slot without a
 * backfill: on an install synced before, those rows have NULLs, and the views would give them NULL ids.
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
        assertThat(new IndexBuilder(yaciDs).buildMissing()).isTrue();
    }

    @Test
    void cleanTablesPass() {
        assertThatCode(() -> new YaciPreconditions(yaciDs).require()).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "update address_utxo set tx_index = null where block = 3               | address_utxo.tx_index",
            "update transaction set tx_index = null where block = 5                | transaction.tx_index",
            "update transaction_metadata set tx_index = null                       | transaction_metadata.tx_index",
            "update datum set slot = null where hash = repeat('d7', 32)            | datum.slot"})
    void aNullColumnFailsWithTheTableAndColumnAndTheRemedy(String makeNull, String column) {
        jdbc.update(makeNull);

        assertThatThrownBy(() -> new YaciPreconditions(yaciDs).require())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(column)
                .hasMessageContaining("backfill");
    }

    /** The tx_index checks read the cx_* expression indexes the views use, not the whole table. */
    @Test
    void txIndexChecksUseTheCxIndexes() throws Exception {
        try (Connection c = yaciDs.getConnection()) {
            JdbcTemplate one = new JdbcTemplate(new SingleConnectionDataSource(c, true));
            one.execute("set enable_seqscan = off");
            for (String[] check : new String[][]{
                    {"address_utxo", "cx_tx_out_tx_id"}, {"transaction", "cx_tx_id"},
                    {"transaction_metadata", "cx_tx_metadata_tx_id"}}) {
                List<String> plan = one.queryForList("explain " + YaciPreconditions.txIndexCheck(check[0]), String.class);
                assertThat(String.join("\n", plan)).as(check[0]).contains(check[1]);
            }
        }
    }
}
