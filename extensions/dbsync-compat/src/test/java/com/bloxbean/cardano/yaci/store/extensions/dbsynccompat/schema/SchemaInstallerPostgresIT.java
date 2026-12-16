package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema;

import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.DbSyncCompatProperties;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.YaciSparseColumns;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.model.Ids;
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
import java.util.Map;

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

    /**
     * A schema installed from scratch while store_state still holds a checkpoint (the schema was dropped, e.g. after a
     * draft V1): the side tables are empty, so the checkpoint and the watch list recorded for them are deleted and the
     * worker starts from block 1. A schema that already exists keeps its checkpoint.
     */
    @Test
    void aFreshSchemaDropsALeftoverCheckpoint() {
        String insert = "insert into store_state (state_id, block, slot, block_hash, data) "
                + "values ('dbsync_compat', 500, 5000, 'aa', '{\"watchFingerprint\":\"x\"}')";
        jdbc.update(insert);
        jdbc.update("insert into store_state (state_id, block) values ('other_store', 7)");

        new SchemaInstaller(yaciDs, properties()).install();

        assertThat(jdbc.queryForList("select state_id from store_state", String.class)).containsExactly("other_store");

        jdbc.update(insert);
        new SchemaInstaller(yaciDs, properties()).install();

        assertThat(jdbc.queryForObject("select block from store_state where state_id = 'dbsync_compat'", Long.class))
                .isEqualTo(500);
    }

    /** An install that fails keeps the checkpoint: V1 and the reset commit together or not at all. */
    @Test
    void aFailedInstallKeepsTheCheckpoint() {
        jdbc.update("insert into store_state (state_id, block, slot, block_hash) values ('dbsync_compat', 500, 5000, 'aa')");
        // V1's views read block.epoch_slot
        jdbc.execute("alter table block rename column epoch_slot to epoch_slot_renamed");

        assertThatThrownBy(() -> new SchemaInstaller(yaciDs, properties()).install()).isInstanceOf(Exception.class);
        assertThat(jdbc.queryForObject("select count(*) from store_state where state_id = 'dbsync_compat'", Integer.class))
                .isEqualTo(1);

        // the retry that applies V1 resets it
        jdbc.execute("alter table block rename column epoch_slot_renamed to epoch_slot");
        new SchemaInstaller(yaciDs, properties()).install();
        assertThat(jdbc.queryForObject("select count(*) from store_state where state_id = 'dbsync_compat'", Integer.class))
                .isZero();
    }

    /** A schema that exists without the history table is refused, and the checkpoint is kept. */
    @Test
    void aSchemaWithoutHistoryIsRefusedAndKeepsTheCheckpoint() {
        jdbc.update("insert into store_state (state_id, block, slot, block_hash) values ('dbsync_compat', 500, 5000, 'aa')");
        jdbc.execute("create schema cexplorer");
        jdbc.execute("create table cexplorer.something (x int)");

        assertThatThrownBy(() -> new SchemaInstaller(yaciDs, properties()).install()).isInstanceOf(Exception.class);
        assertThat(jdbc.queryForObject("select count(*) from store_state where state_id = 'dbsync_compat'", Integer.class))
                .isEqualTo(1);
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
                .contains("multi_asset", "watched_asset_output", "watched_output", "watched_tx_in", "datum", "epoch_nonce", "index_name_holder",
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
        jdbc.update("insert into epoch_param (epoch, params) values (3, '{\"protocol_major_ver\": 7, \"max_tx_size\": 16384}')");
        jdbc.update("insert into cexplorer.epoch_nonce (epoch, nonce) values (3, decode('0102', 'hex'))");

        assertThat(jdbc.queryForObject("select id from cexplorer.block", Long.class)).isEqualTo(7L);
        assertThat(jdbc.queryForObject("select id from cexplorer.tx", Long.class)).isEqualTo((7L << 36) | (2L << 24));
        assertThat(jdbc.queryForObject("select max_tx_size from cexplorer.epoch_param where epoch_no = 3", Integer.class))
                .isEqualTo(16384);
        assertThat(jdbc.queryForObject("select encode(nonce, 'hex') from cexplorer.epoch_param where epoch_no = 3", String.class))
                .isEqualTo("0102");
    }

    /**
     * db-sync has no epoch_param row for a Byron epoch; yaci keeps one with empty params. The view lists Shelley-era
     * rows only (those carrying protocol_major_ver), as db-sync does.
     */
    @Test
    void epochParamLeavesOutByronEpochs() {
        new SchemaInstaller(yaciDs, properties()).install();
        jdbc.update("insert into epoch_param (epoch, params) select e, '{}'::jsonb from generate_series(0, 3) e");
        jdbc.update("insert into epoch_param (epoch, params) values (4, '{\"protocol_major_ver\": 2, \"max_tx_size\": 16384}')");

        assertThat(jdbc.queryForList("select epoch_no from cexplorer.epoch_param order by epoch_no", Integer.class))
                .containsExactly(4);
        assertThat(jdbc.queryForList("select nonce from cexplorer.epoch_param where epoch_no = 0", byte[].class)).isEmpty();
    }

    /**
     * tx_out lists the watched outputs only (watched_output, filled by the worker), with the ids stored there and the
     * other columns from address_utxo; ids never depend on yaci's sparse columns. tx_metadata and tx take tx_index from
     * yaci's transaction row: address_utxo.tx_index and transaction_metadata.tx_index are NULL on rows synced before
     * yaci added them. Genesis transactions (block -1) have no tx_index and keep NULL ids.
     */
    @Test
    void txOutListsWatchedOutputsWithStoredIds() throws Exception {
        new SchemaInstaller(yaciDs, properties()).install();
        try (Connection c = yaciDs.getConnection()) {
            ScriptUtils.executeSqlScript(c, new ClassPathResource("seed-chain.sql"));
        }
        jdbc.update("insert into transaction_metadata (id, slot, tx_hash, label, body, block, tx_index) "
                + "values (gen_random_uuid(), 30, ?, '674', '{\"a\":1}', 3, 1)", "21".repeat(32));
        jdbc.update("insert into transaction (tx_hash, block, tx_index, slot) values (?, -1, null, 0)", "9a".repeat(32));
        // as the worker leaves them: T1#0 (spent by T3) and T1c#0
        jdbc.update("insert into cexplorer.watched_output (tx_out_id, tx_id, tx_hash, output_index, block, slot) values "
                        + "(?, ?, ?, 0, 2, 20), (?, ?, ?, 0, 2, 20)",
                Ids.txOutId(2, 0, 0), Ids.txId(2, 0), "11".repeat(32), Ids.txOutId(2, 2, 0), Ids.txId(2, 2), "13".repeat(32));
        // and T1#0's spend by T3 as the worker records it: consumed_by_tx_id is read from watched_tx_in
        jdbc.update("insert into cexplorer.watched_tx_in (tx_in_id, tx_out_id, tx_out_index, block, slot) values (?, ?, 0, 5, 50)",
                Ids.txId(5, 0), Ids.txId(2, 0));
        YaciSparseColumns.nullOut(jdbc);

        // only the watched outputs; T1#0 is consumed by T3 (block 5, tx 0)
        assertThat(jdbc.queryForList("select id from cexplorer.tx_out order by id", Long.class))
                .containsExactly(Ids.txOutId(2, 0, 0), Ids.txOutId(2, 2, 0));
        assertThat(jdbc.queryForMap("select tx_id, index, address, value::text as value, consumed_by_tx_id "
                + "from cexplorer.tx_out where id = ?", Ids.txOutId(2, 0, 0)))
                .containsEntry("tx_id", Ids.txId(2, 0)).containsEntry("index", 0).containsEntry("address", "addr_test1other")
                .containsEntry("value", "2000000").containsEntry("consumed_by_tx_id", Ids.txId(5, 0));
        assertThat(jdbc.queryForMap("select tx_id, address, consumed_by_tx_id from cexplorer.tx_out where id = ?",
                Ids.txOutId(2, 2, 0)))
                .containsEntry("tx_id", Ids.txId(2, 2)).containsEntry("address", "addr_test1watched")
                .containsEntry("consumed_by_tx_id", null);
        assertThat(jdbc.queryForMap("select tx_id, key::text as key, json::text as json from cexplorer.tx_metadata"))
                .containsEntry("tx_id", Ids.txId(3, 1)).containsEntry("key", "674").containsEntry("json", "{\"a\": 1}");
        assertThat(jdbc.queryForObject("select count(*) from cexplorer.tx where id is null", Integer.class)).isEqualTo(1);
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
