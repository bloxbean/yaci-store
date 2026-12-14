package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema;

import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.DbSyncCompatProperties;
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
import java.sql.ResultSetMetaData;
import java.sql.Types;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers(disabledWithoutDocker = true)
class SchemaInstallerPostgresIT {

    private static final String YACI_SCHEMA = "yaci_store";

    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16");

    private DriverManagerDataSource yaciDs;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() throws Exception {
        DriverManagerDataSource admin = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        JdbcTemplate adminJdbc = new JdbcTemplate(admin);
        adminJdbc.execute("drop schema if exists cexplorer cascade");
        adminJdbc.execute("drop schema if exists " + YACI_SCHEMA + " cascade");
        adminJdbc.execute("create schema " + YACI_SCHEMA);

        // yaci's tables live in their own schema, which is the connection's current schema, as in an application
        String sep = PG.getJdbcUrl().contains("?") ? "&" : "?";
        yaciDs = new DriverManagerDataSource(PG.getJdbcUrl() + sep + "currentSchema=" + YACI_SCHEMA,
                PG.getUsername(), PG.getPassword());
        try (Connection c = yaciDs.getConnection()) {
            ScriptUtils.executeSqlScript(c, new ClassPathResource("yaci-tables.sql"));
        }
        jdbc = new JdbcTemplate(yaciDs);
    }

    private static DbSyncCompatProperties properties(String... nameHolders) {
        DbSyncCompatProperties properties = new DbSyncCompatProperties();
        properties.setNameHolderIndexes(List.of(nameHolders));
        return properties;
    }

    @Test
    void installsSchemaViewsAndNameHolders() throws Exception {
        new SchemaInstaller(yaciDs, properties("idx_a", "idx_b")).install();

        assertThat(jdbc.queryForList(
                "select table_name from information_schema.views where table_schema = 'cexplorer'", String.class))
                .containsExactlyInAnyOrder("block", "tx", "tx_out", "tx_in", "ma_tx_out", "tx_metadata", "epoch_param");
        assertThat(jdbc.queryForList(
                "select indexname from pg_indexes where schemaname = 'cexplorer' and tablename = 'index_name_holder'", String.class))
                .contains("idx_a", "idx_b");
        assertThat(jdbc.queryForList(
                "select tablename from pg_tables where schemaname = 'cexplorer'", String.class))
                .contains("multi_asset", "watched_asset_output", "watched_tx_in", "datum", "epoch_nonce", "index_name_holder",
                        "recent_block");
        // rollbacks delete multi_asset rows by first_block; recent_block is keyed by block
        assertThat(jdbc.queryForList("select indexdef from pg_indexes where schemaname = 'cexplorer' and tablename = 'multi_asset'",
                String.class)).anyMatch(d -> d.endsWith("(first_block)"));
        assertThat(jdbc.queryForMap("select data_type, is_nullable from information_schema.columns "
                + "where table_schema = 'cexplorer' and table_name = 'recent_block' and column_name = 'hash'"))
                .containsEntry("data_type", "character varying").containsEntry("is_nullable", "NO");
        assertThat(jdbc.queryForObject("select count(*) from information_schema.table_constraints "
                + "where table_schema = 'cexplorer' and table_name = 'recent_block' and constraint_type = 'PRIMARY KEY'", Integer.class))
                .isEqualTo(1);

        // multi_asset ids are assigned by the worker (max + row_number), not by a sequence
        assertThat(jdbc.queryForObject("select count(*) from information_schema.sequences where sequence_schema = 'cexplorer'",
                Integer.class)).isZero();
        assertThat(jdbc.queryForMap("select column_default from information_schema.columns "
                + "where table_schema = 'cexplorer' and table_name = 'multi_asset' and column_name = 'id'"))
                .containsEntry("column_default", null);
        // datum.id as in db-sync
        assertThat(jdbc.queryForMap("select data_type, is_identity from information_schema.columns "
                + "where table_schema = 'cexplorer' and table_name = 'datum' and column_name = 'id'"))
                .containsEntry("data_type", "bigint").containsEntry("is_identity", "YES");

        try (Connection c = yaciDs.getConnection();
             var rs = c.createStatement().executeQuery("select block_no from cexplorer.block limit 0")) {
            ResultSetMetaData md = rs.getMetaData();
            assertThat(md.getColumnType(1)).isEqualTo(Types.INTEGER);
            assertThat(md.getColumnTypeName(1)).isEqualTo("int4");
        }
    }

    @Test
    void viewsSynthesizeDbSyncIds() {
        new SchemaInstaller(yaciDs, properties()).install();
        jdbc.update("insert into block (hash, number, epoch, slot, epoch_slot, block_time, no_of_txs) values (?, 7, 3, 70, 10, 1000, 1)",
                "ab".repeat(32));
        jdbc.update("insert into transaction (tx_hash, tx_index, block, invalid) values (?, 2, 7, false)", "cd".repeat(32));
        jdbc.update("insert into epoch_param (epoch, params) values (3, '{\"max_tx_size\": 16384}')");
        jdbc.update("insert into cexplorer.epoch_nonce (epoch, nonce) values (3, decode('0102', 'hex'))");

        assertThat(jdbc.queryForObject("select id from cexplorer.block", Long.class)).isEqualTo(7L);
        assertThat(jdbc.queryForObject("select id from cexplorer.tx", Long.class)).isEqualTo((7L << 36) | (2L << 24));
        assertThat(jdbc.queryForObject("select max_tx_size from cexplorer.epoch_param where epoch_no = 3", Integer.class))
                .isEqualTo(16384);
        assertThat(jdbc.queryForObject("select encode(nonce, 'hex') from cexplorer.epoch_param where epoch_no = 3", String.class))
                .isEqualTo("0102");
    }

    @Test
    void rejectsUnsafeIdentifier() {
        SchemaInstaller installer = new SchemaInstaller(yaciDs, properties("x; DROP TABLE block"));

        assertThatThrownBy(installer::install).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("x; DROP TABLE block");
        assertThat(jdbc.queryForObject("select count(*) from pg_namespace where nspname = 'cexplorer'", Integer.class))
                .isZero();
        assertThat(jdbc.queryForObject("select count(*) from information_schema.tables where table_name = 'block'", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void rejectsUnsafeSchemaName() {
        DbSyncCompatProperties properties = properties();
        properties.setSchema("Bad-Schema");

        assertThatThrownBy(() -> new SchemaInstaller(yaciDs, properties).install())
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void installIsIdempotent() {
        SchemaInstaller installer = new SchemaInstaller(yaciDs, properties("idx_a"));
        installer.install();
        installer.install();

        assertThat(jdbc.queryForObject(
                "select count(*) from pg_indexes where schemaname = 'cexplorer' and indexname = 'idx_a'", Integer.class))
                .isEqualTo(1);
    }

    @Test
    void doesNotTouchYaciSchemaHistory() {
        jdbc.execute("create table flyway_schema_history (installed_rank int)");
        new SchemaInstaller(yaciDs, properties()).install();

        assertThat(jdbc.queryForObject("select count(*) from " + YACI_SCHEMA + ".flyway_schema_history", Integer.class)).isZero();
        assertThat(jdbc.queryForObject(
                "select count(*) from cexplorer.dbsync_compat_schema_history", Integer.class)).isPositive();
    }
}
