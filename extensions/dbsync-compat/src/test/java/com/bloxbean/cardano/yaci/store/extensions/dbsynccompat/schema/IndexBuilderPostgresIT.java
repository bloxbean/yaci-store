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
