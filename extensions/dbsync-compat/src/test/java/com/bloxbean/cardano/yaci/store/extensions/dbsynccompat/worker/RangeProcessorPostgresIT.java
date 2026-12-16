package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.DbSyncCompatProperties;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.YaciSparseColumns;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.model.AssetPositions;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.model.Ids;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.nonce.NonceWriter;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.nonce.PreviewNonceFixture;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema.SchemaInstaller;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers(disabledWithoutDocker = true)
class RangeProcessorPostgresIT {

    private static final String YACI_SCHEMA = "yaci_store";
    private static final String WATCHED_ADDRESS = "addr_test1watched";
    private static final String P = "aa".repeat(28);
    private static final String T1 = "11".repeat(32);
    private static final String T2 = "21".repeat(32);
    private static final Checkpoint GENESIS = new Checkpoint(0, 0, null);

    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16");

    private DriverManagerDataSource yaciDs;
    private JdbcTemplate jdbc;
    private RangeProcessor processor;

    @BeforeEach
    void setUp() throws Exception {
        DriverManagerDataSource admin = new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
        JdbcTemplate adminJdbc = new JdbcTemplate(admin);
        adminJdbc.execute("drop schema if exists cexplorer cascade");
        adminJdbc.execute("drop schema if exists " + YACI_SCHEMA + " cascade");
        adminJdbc.execute("create schema " + YACI_SCHEMA);

        String sep = PG.getJdbcUrl().contains("?") ? "&" : "?";
        yaciDs = new DriverManagerDataSource(PG.getJdbcUrl() + sep + "currentSchema=" + YACI_SCHEMA,
                PG.getUsername(), PG.getPassword());
        try (Connection c = yaciDs.getConnection()) {
            ScriptUtils.executeSqlScript(c, new ClassPathResource("yaci-tables.sql"));
        }
        DbSyncCompatProperties properties = new DbSyncCompatProperties();
        properties.setWatchAddresses(List.of(WATCHED_ADDRESS));
        properties.setWatchPolicies(List.of(P.toUpperCase()));
        new SchemaInstaller(yaciDs, properties).install();
        try (Connection c = yaciDs.getConnection()) {
            ScriptUtils.executeSqlScript(c, new ClassPathResource("seed-chain.sql"));
        }
        jdbc = new JdbcTemplate(yaciDs);
        processor = new RangeProcessor(yaciDs, properties, nonceWriter(yaciDs, properties));
    }

    @ParameterizedTest(name = "sparse yaci columns NULL: {0}")
    @ValueSource(booleans = {false, true})
    void processesRange(boolean sparse) {
        sparse(sparse);
        Checkpoint cp = processor.process(GENESIS, 20);

        assertThat(cp).isEqualTo(new Checkpoint(20, 200, blockHash(20)));

        // multi_asset ids in first-mint order: block, then tx_index, then unit
        assertThat(jdbc.queryForList("select encode(policy, 'hex') || encode(name, 'hex') from cexplorer.multi_asset order by id",
                String.class))
                .containsExactly(P + "01", "bb".repeat(28) + "02", "01".repeat(28) + "00", P + "03");
        assertThat(jdbc.queryForList("select id from cexplorer.multi_asset order by id", Long.class))
                .containsExactly(1L, 2L, 3L, 4L);
        assertThat(jdbc.queryForMap("select fingerprint, first_block, first_slot from cexplorer.multi_asset where id = 4"))
                .containsEntry("fingerprint", "asset1p03").containsEntry("first_block", 3L).containsEntry("first_slot", 30L);

        // watched outputs: T1#0 (aa..01 at position 2), T2#0 (aa..03), T9#0 (aa..01)
        assertThat(count("watched_asset_output")).isEqualTo(3);
        long t1o0 = Ids.txOutId(2, 0, 0);
        assertThat(jdbc.queryForMap("select position, ident, quantity, tx_out_id, id, block, slot "
                + "from cexplorer.watched_asset_output where tx_hash = ? and output_index = 0", T1))
                .containsEntry("position", 2).containsEntry("ident", 1L)
                .containsEntry("tx_out_id", t1o0).containsEntry("id", Ids.maTxOutId(t1o0, 2))
                .containsEntry("block", 2L).containsEntry("slot", 20L);
        long t2o0 = Ids.txOutId(3, 1, 0);
        assertThat(jdbc.queryForMap("select position, ident, tx_out_id, id "
                + "from cexplorer.watched_asset_output where tx_hash = ? and output_index = 0", T2))
                .containsEntry("position", 1).containsEntry("ident", 4L)
                .containsEntry("tx_out_id", t2o0).containsEntry("id", Ids.maTxOutId(t2o0, 1));
        assertThat(jdbc.queryForObject("select quantity::text from cexplorer.watched_asset_output where tx_hash = ?",
                String.class, T2)).isEqualTo("9");

        // every output at the watched address or holding a watched asset, with its ids stored: T1#0 (asset), T1#1
        // (address), T1c#0 (address), T2#0 (asset), T2#1 (address), T9#0 (asset); tx_out lists exactly these
        assertThat(jdbc.queryForList("select tx_out_id, tx_id, tx_hash, output_index, block, slot from cexplorer.watched_output "
                + "order by tx_out_id"))
                .containsExactly(
                        watchedOutput(2, 0, T1, 0, 20), watchedOutput(2, 0, T1, 1, 20),
                        watchedOutput(2, 2, "13".repeat(32), 0, 20),
                        watchedOutput(3, 1, T2, 0, 30), watchedOutput(3, 1, T2, 1, 30),
                        watchedOutput(9, 0, "91".repeat(32), 0, 90));
        assertThat(jdbc.queryForList("select id from cexplorer.tx_out order by id", Long.class))
                .isEqualTo(jdbc.queryForList("select tx_out_id from cexplorer.watched_output order by tx_out_id", Long.class));
        assertThat(jdbc.queryForMap("select tx_id, index, address, value::text as value, consumed_by_tx_id "
                + "from cexplorer.tx_out where id = ?", Ids.txOutId(2, 0, 1)))
                .containsEntry("tx_id", Ids.txId(2, 0)).containsEntry("index", 1).containsEntry("address", WATCHED_ADDRESS)
                .containsEntry("value", "3000000").containsEntry("consumed_by_tx_id", Ids.txId(5, 0));
        assertThat(spendsWithoutWatchedOutput()).isZero();

        // spends of T1#0 (watched asset) and T1#1 (watched address) by T3; U0#0 is not watched
        assertThat(jdbc.queryForList("select tx_in_id, tx_out_id, tx_out_index, block, slot from cexplorer.watched_tx_in "
                + "order by tx_out_index"))
                .containsExactly(
                        Map.of("tx_in_id", Ids.txId(5, 0), "tx_out_id", Ids.txId(2, 0), "tx_out_index", 0,
                                "block", 5L, "slot", 50L),
                        Map.of("tx_in_id", Ids.txId(5, 0), "tx_out_id", Ids.txId(2, 0), "tx_out_index", 1,
                                "block", 5L, "slot", 50L));

        // datums of watched outputs: inline d87980 (T1#1), d2..d2 by hash (T2#0, T2#1) and d7..d7 by hash (T1c#0,
        // CBOR seen in block 7); Tz's datum is not watched
        assertThat(count("datum")).isEqualTo(3);
        String inlineHash = HexFormat.of().formatHex(Blake2bUtil.blake2bHash256(HexFormat.of().parseHex("d87980")));
        assertThat(jdbc.queryForMap("select value = '{\"constructor\":0,\"fields\":[]}'::jsonb as ok, encode(bytes, 'hex') as bytes, "
                + "cbor_md5 = md5('d87980') as md5_ok from cexplorer.datum where hash = decode(?, 'hex')", inlineHash))
                .containsEntry("ok", true).containsEntry("bytes", "d87980").containsEntry("md5_ok", true);
        assertThat(jdbc.queryForMap("select value = '{\"int\":42}'::jsonb as ok, encode(bytes, 'hex') as bytes, cbor_md5 "
                + "from cexplorer.datum where hash = decode(?, 'hex')", "d2".repeat(32)))
                .containsEntry("ok", true).containsEntry("bytes", "182a").containsEntry("cbor_md5", null);

        assertThat(jdbc.queryForMap("select block, slot, block_hash, data from store_state where state_id = 'dbsync_compat'"))
                .containsEntry("block", 20L).containsEntry("slot", 200L).containsEntry("block_hash", blockHash(20))
                .containsEntry("data", "{}");
        // one recent_block row per processed block, with yaci's hash
        assertThat(jdbc.queryForList("select block, hash from cexplorer.recent_block order by block"))
                .isEqualTo(jdbc.queryForList("select number as block, hash from block order by number"));
    }

    @ParameterizedTest(name = "sparse yaci columns NULL: {0}")
    @ValueSource(booleans = {false, true})
    void resultsDoNotDependOnBatchBoundaries(boolean sparse) {
        sparse(sparse);
        processor.process(GENESIS, 20);
        Map<String, List<Map<String, Object>>> single = sideTables();
        reset();

        Checkpoint cp = GENESIS;
        // 0..2 creates T1c#0 whose datum CBOR only appears in block 7, picked up by the 4..9 batch
        for (long to : new long[]{2, 3, 4, 9, 20}) {
            cp = processor.process(cp, to);
        }
        assertThat(cp.block()).isEqualTo(20);
        // the spends in block 5 of outputs created in block 2 are found through the side tables
        assertThat(sideTables()).isEqualTo(single);
    }

    @ParameterizedTest(name = "sparse yaci columns NULL: {0}")
    @ValueSource(booleans = {false, true})
    void datumWhoseCborAppearsInALaterBlock(boolean sparse) {
        sparse(sparse);
        String d7 = "d7".repeat(32);
        Checkpoint cp = processor.process(GENESIS, 5);
        assertThat(jdbc.queryForObject("select count(*) from cexplorer.datum where hash = decode(?, 'hex')", Integer.class, d7))
                .isZero();

        processor.process(cp, 10);
        assertThat(jdbc.queryForMap("select value = '{\"int\":99}'::jsonb as ok, encode(bytes, 'hex') as bytes, cbor_md5 "
                + "from cexplorer.datum where hash = decode(?, 'hex')", d7))
                .containsEntry("ok", true).containsEntry("bytes", "1863").containsEntry("cbor_md5", null);
        Map<String, List<Map<String, Object>>> twoBatches = sideTables();

        reset();
        processor.process(GENESIS, 10);
        assertThat(sideTables()).isEqualTo(twoBatches);
    }

    /**
     * yaci never rolls back datum rows, but it does delete the transaction that first carried a datum's CBOR: the datum's
     * created_at_tx then names no transaction. Its first-seen slot falls back to datum.slot; with neither, the time the
     * CBOR was first seen is unknown and it counts as known to every batch (direction (a), by the output's datum hash).
     */
    @ParameterizedTest(name = "datum.slot kept: {0}")
    @ValueSource(booleans = {true, false})
    void datumWhoseCreatingTransactionIsGone(boolean slotKept) {
        String d7 = "d7".repeat(32);
        jdbc.update("delete from transaction where tx_hash = ?", "71".repeat(32));
        if (!slotKept) {
            jdbc.update("update datum set slot = null where hash = ?", d7);
        }

        Checkpoint cp = processor.process(GENESIS, 5);
        // datum.slot 70: first seen after block 5; no slot at all: known from the start
        assertThat(jdbc.queryForObject("select count(*) from cexplorer.datum where hash = decode(?, 'hex')", Integer.class, d7))
                .isEqualTo(slotKept ? 0 : 1);

        processor.process(cp, 10);
        assertThat(jdbc.queryForMap("select value = '{\"int\":99}'::jsonb as ok, encode(bytes, 'hex') as bytes "
                + "from cexplorer.datum where hash = decode(?, 'hex')", d7))
                .containsEntry("ok", true).containsEntry("bytes", "1863");
        Map<String, List<Map<String, Object>>> twoBatches = sideTables();

        reset();
        processor.process(GENESIS, 10);
        assertThat(sideTables()).isEqualTo(twoBatches);
    }

    @Test
    void sameAssetInSeveralOutputs() {
        String u = P + "75";
        String v = P + "76";
        String tx = "c1".repeat(32);
        jdbc.update("insert into transaction (tx_hash, block, tx_index, slot, invalid) values (?, 12, 0, 120, false)", tx);
        jdbc.update("insert into assets (id, slot, tx_hash, policy, asset_name, unit, fingerprint, quantity, mint_type, block, tx_index) "
                + "values (gen_random_uuid(), 120, ?, ?, '75', ?, 'asset1u', 30, 'MINT', 12, 0), "
                + "(gen_random_uuid(), 120, ?, ?, '76', ?, 'asset1v', 4, 'MINT', 12, 0)", tx, P, u, tx, P, v);
        String o0 = "[{\"unit\":\"lovelace\",\"quantity\":1},{\"unit\":\"" + u + "\",\"quantity\":10}]";
        String o2 = "[{\"unit\":\"lovelace\",\"quantity\":1},{\"unit\":\"" + v + "\",\"quantity\":4},{\"unit\":\"" + u + "\",\"quantity\":10}]";
        for (Object[] o : new Object[][]{{0, o0}, {1, o0}, {2, o2}}) {
            jdbc.update("insert into address_utxo (tx_hash, output_index, block, tx_index, slot, owner_addr, lovelace_amount, amounts) "
                    + "values (?, ?, 12, 0, 120, 'addr_test1other', 1, ?::jsonb)", tx, o[0], o[1]);
        }

        processor.process(storedCheckpoint(11), 12);

        List<Map<String, Object>> rows = jdbc.queryForList(
                "select output_index, position, ident, id, tx_out_id from cexplorer.watched_asset_output order by output_index, position");
        assertThat(rows).hasSize(4);
        long identU = jdbc.queryForObject("select id from cexplorer.multi_asset where name = decode('75', 'hex')", Long.class);
        long identV = jdbc.queryForObject("select id from cexplorer.multi_asset where name = decode('76', 'hex')", Long.class);
        assertThat(identU).isEqualTo(1L);
        assertThat(identV).isEqualTo(2L);
        Map<String, Integer> p0 = AssetPositions.of(o0);
        Map<String, Integer> p2 = AssetPositions.of(o2);
        assertThat(rows).extracting(r -> List.of(r.get("output_index"), r.get("position"), r.get("ident")))
                .containsExactly(
                        List.of(0, p0.get(u), identU),
                        List.of(1, p0.get(u), identU),
                        List.of(2, p2.get(v), identV),
                        List.of(2, p2.get(u), identU));
        assertThat(rows).allSatisfy(r -> assertThat(r.get("id"))
                .isEqualTo(Ids.maTxOutId((Long) r.get("tx_out_id"), (Integer) r.get("position"))));
    }

    /**
     * As db-sync: an invalid tx's collateral-return output is in tx_out (and its watched assets in ma_tx_out), and its
     * collateral inputs count as consumed by it (tx_out.consumed_by_tx_id, tx_in).
     */
    @ParameterizedTest(name = "sparse yaci columns NULL: {0}")
    @ValueSource(booleans = {false, true})
    void collateralReturnAndCollateralInputsOfAnInvalidTx(boolean sparse) {
        String bad = "e1".repeat(32);
        // invalid tx in block 6: collateral input T2#1 (watched address), collateral return at the watched address
        // holding 2 of aa..03
        jdbc.update("insert into transaction (tx_hash, block, tx_index, slot, invalid) values (?, 6, 0, 60, true)", bad);
        jdbc.update("insert into address_utxo (tx_hash, output_index, block, tx_index, slot, owner_addr, lovelace_amount, "
                + "amounts, is_collateral_return) values (?, 1, 6, 0, 60, ?, 2000000, ?::jsonb, true)", bad, WATCHED_ADDRESS,
                "[{\"unit\":\"lovelace\",\"quantity\":2000000},{\"unit\":\"" + P + "03\",\"quantity\":2}]");
        jdbc.update("insert into tx_input (tx_hash, output_index, spent_at_slot, spent_at_block, spent_at_block_hash, spent_tx_hash) "
                + "values (?, 1, 60, 6, ?, ?)", T2, blockHash(6), bad);
        sparse(sparse);

        processor.process(GENESIS, 20);

        long badTx = Ids.txId(6, 0);
        long collateralReturn = Ids.txOutId(6, 0, 1);
        assertThat(jdbc.queryForObject("select valid_contract from cexplorer.tx where id = ?", Boolean.class, badTx)).isFalse();
        assertThat(jdbc.queryForMap("select tx_id, index, address, value::text as value from cexplorer.tx_out where id = ?",
                collateralReturn))
                .containsEntry("tx_id", badTx).containsEntry("index", 1).containsEntry("address", WATCHED_ADDRESS)
                .containsEntry("value", "2000000");
        assertThat(jdbc.queryForMap("select id, ident, quantity::text as quantity from cexplorer.ma_tx_out where tx_out_id = ?",
                collateralReturn))
                .containsEntry("id", Ids.maTxOutId(collateralReturn, 1)).containsEntry("ident", 4L).containsEntry("quantity", "2");

        // the collateral input is consumed by the invalid tx
        long t2o1 = Ids.txOutId(3, 1, 1);
        assertThat(jdbc.queryForObject("select consumed_by_tx_id from cexplorer.tx_out where id = ?", Long.class, t2o1))
                .isEqualTo(badTx);
        assertThat(jdbc.queryForList("select tx_in_id from cexplorer.tx_in where tx_out_id = ? and tx_out_index = 1",
                Long.class, Ids.txId(3, 1))).containsExactly(badTx);
        assertThat(spendsWithoutWatchedOutput()).isZero();
    }

    @Test
    void noPartialBatchOnFailure() {
        jdbc.update("insert into store_state (state_id, block, slot, block_hash, data) values ('dbsync_compat', 0, 0, null, ?)",
                "{\"keep\":1}");
        // a row the batch will insert again: the batch hits the primary key of watched_asset_output
        jdbc.update("insert into cexplorer.watched_asset_output (tx_hash, output_index, position, ident, quantity, tx_out_id, id) "
                + "values (?, 0, 2, 99, 1, 0, 0)", T1);

        assertThatThrownBy(() -> processor.process(GENESIS, 20)).isInstanceOf(DuplicateKeyException.class);

        assertThat(count("multi_asset")).isZero();
        assertThat(count("watched_asset_output")).isEqualTo(1);
        assertThat(count("watched_output")).isZero();
        assertThat(count("watched_tx_in")).isZero();
        assertThat(count("datum")).isZero();
        assertThat(count("recent_block")).isZero();
        assertThat(count("epoch_nonce")).isZero();
        assertThat(jdbc.queryForMap("select block, slot, block_hash, data from store_state where state_id = 'dbsync_compat'"))
                .containsEntry("block", 0L).containsEntry("slot", 0L).containsEntry("block_hash", null)
                .containsEntry("data", "{\"keep\":1}");

        // the retry after the cause is gone assigns the same dense multi_asset ids and keeps unknown data keys
        jdbc.update("delete from cexplorer.watched_asset_output");
        processor.process(GENESIS, 20);
        assertThat(jdbc.queryForList("select id from cexplorer.multi_asset order by id", Long.class))
                .containsExactly(1L, 2L, 3L, 4L);
        assertThat(jdbc.queryForObject("select data from store_state where state_id = 'dbsync_compat'", String.class))
                .isEqualTo("{\"keep\":1}");
        assertThat(count("recent_block")).isEqualTo(20);
    }

    @Test
    void undecodableDatumIsStoredWithoutValue() {
        String tx = "c2".repeat(32);
        jdbc.update("insert into transaction (tx_hash, block, tx_index, slot, invalid) values (?, 13, 0, 130, false)", tx);
        jdbc.update("insert into address_utxo (tx_hash, output_index, block, tx_index, slot, owner_addr, lovelace_amount, amounts, inline_datum) "
                + "values (?, 0, 13, 0, 130, ?, 1, '[{\"unit\":\"lovelace\",\"quantity\":1}]', 'f5')", tx, WATCHED_ADDRESS);

        Checkpoint cp = processor.process(storedCheckpoint(12), 13);

        assertThat(cp.block()).isEqualTo(13);
        String hash = HexFormat.of().formatHex(Blake2bUtil.blake2bHash256(new byte[]{(byte) 0xf5}));
        assertThat(jdbc.queryForMap("select value, encode(bytes, 'hex') as bytes, cbor_md5 = md5('f5') as md5_ok "
                + "from cexplorer.datum where hash = decode(?, 'hex')", hash))
                .containsEntry("value", null).containsEntry("bytes", "f5").containsEntry("md5_ok", true);
    }

    @Test
    void emptyBlocks() {
        Checkpoint cp = processor.process(storedCheckpoint(10), 15);

        assertThat(cp).isEqualTo(new Checkpoint(15, 150, blockHash(15)));
        assertThat(count("multi_asset") + count("watched_asset_output") + count("watched_output") + count("watched_tx_in")
                + count("datum")).isZero();
        assertThat(jdbc.queryForObject("select block from store_state where state_id = 'dbsync_compat'", Long.class))
                .isEqualTo(15L);
    }

    @Test
    void toBlockAtOrBeforeCheckpointIsANoOp() {
        Checkpoint from = new Checkpoint(5, 50, blockHash(5));

        assertThat(processor.process(from, 5)).isSameAs(from);
        assertThat(processor.process(from, 3)).isSameAs(from);
        assertThat(jdbc.queryForObject("select count(*) from store_state", Integer.class)).isZero();
    }

    @Test
    void checkpointNoLongerOnYaciChainIsRejected() {
        Checkpoint cp = processor.process(GENESIS, 10);
        Map<String, List<Map<String, Object>>> before = sideTables();
        Map<String, Object> stateBefore = jdbc.queryForMap("select block, slot, block_hash, data from store_state");
        jdbc.update("update block set hash = 'e' || substr(hash, 2) where number = 10");

        assertThatThrownBy(() -> processor.process(cp, 20)).isInstanceOf(ChainMovedException.class);
        // a checkpoint block yaci no longer has at all is rejected too
        jdbc.update("delete from block where number = 10");
        assertThatThrownBy(() -> processor.process(cp, 20)).isInstanceOf(ChainMovedException.class);

        assertThat(sideTables()).isEqualTo(before);
        assertThat(count("recent_block")).isEqualTo(10);
        assertThat(jdbc.queryForMap("select block, slot, block_hash, data from store_state")).isEqualTo(stateBefore);
    }

    /**
     * The checkpoint moves only from where the batch started: a worker that lost its lock (a stale checkpoint) cannot
     * move it backwards, which would make every later batch hit unique violations.
     */
    @Test
    void batchFromAStaleCheckpointIsRejected() {
        Checkpoint stale = processor.process(GENESIS, 5);
        processor.process(stale, 10); // another worker advanced meanwhile
        Map<String, List<Map<String, Object>>> before = sideTables();
        Map<String, Object> stateBefore = jdbc.queryForMap("select block, slot, block_hash, data from store_state");

        assertThatThrownBy(() -> processor.process(stale, 8)).isInstanceOf(ChainMovedException.class)
                .hasMessageContaining("block 10");
        assertThatThrownBy(() -> processor.process(GENESIS, 3)).isInstanceOf(ChainMovedException.class);
        // same number, other hash
        assertThatThrownBy(() -> processor.process(new Checkpoint(10, 100, "ff".repeat(32)), 12))
                .isInstanceOf(ChainMovedException.class);

        assertThat(sideTables()).isEqualTo(before);
        assertThat(count("recent_block")).isEqualTo(10);
        assertThat(jdbc.queryForMap("select block, slot, block_hash, data from store_state")).isEqualTo(stateBefore);
    }

    @Test
    void toBlockBeyondYaciIsRejected() {
        // yaci rolled back below toBlock after the worker read its cursor: the worker checks the chain again
        assertThatThrownBy(() -> processor.process(GENESIS, 21)).isInstanceOf(ChainMovedException.class)
                .hasMessageContaining("21");
        assertThat(jdbc.queryForObject("select count(*) from store_state", Integer.class)).isZero();
    }

    private void sparse(boolean sparse) {
        if (sparse) {
            YaciSparseColumns.nullOut(jdbc);
        }
    }

    private void reset() {
        for (String t : List.of("multi_asset", "watched_asset_output", "watched_output", "watched_tx_in", "datum", "recent_block")) {
            jdbc.update("delete from cexplorer." + t);
        }
        jdbc.update("delete from store_state");
    }

    private Map<String, List<Map<String, Object>>> sideTables() {
        return Map.of(
                "multi_asset", jdbc.queryForList("select id, encode(policy, 'hex') p, encode(name, 'hex') n, fingerprint, first_block, first_slot "
                        + "from cexplorer.multi_asset order by id"),
                "watched_asset_output", jdbc.queryForList("select * from cexplorer.watched_asset_output order by id"),
                "watched_output", jdbc.queryForList("select * from cexplorer.watched_output order by tx_out_id"),
                "watched_tx_in", jdbc.queryForList("select * from cexplorer.watched_tx_in order by tx_out_id, tx_out_index"),
                "datum", jdbc.queryForList("select encode(hash, 'hex') h, value::text v, encode(bytes, 'hex') b, cbor_md5 "
                        + "from cexplorer.datum order by hash"));
    }

    /** Spends whose spent output has no watched_output row: always none. */
    private int spendsWithoutWatchedOutput() {
        return jdbc.queryForObject("select count(*) from cexplorer.watched_tx_in i where not exists (select 1 from "
                + "cexplorer.watched_output o where o.tx_out_id = i.tx_out_id | (i.tx_out_index::bigint << 12))", Integer.class);
    }

    private static Map<String, Object> watchedOutput(long block, int txIndex, String txHash, int outputIndex, long slot) {
        return Map.of("tx_out_id", Ids.txOutId(block, txIndex, outputIndex), "tx_id", Ids.txId(block, txIndex),
                "tx_hash", txHash, "output_index", outputIndex, "block", block, "slot", slot);
    }

    private int count(String table) {
        return jdbc.queryForObject("select count(*) from cexplorer." + table, Integer.class);
    }

    /**
     * One batch crossing several epoch boundaries, and ending exactly on an epoch's first block, writes a nonce row per
     * epoch at that epoch's first block; the rows do not depend on the batch size.
     */
    @Test
    void writesANonceRowAtEveryEpochBoundaryItCrosses() {
        jdbc.update("update block set epoch = 1, epoch_slot = slot - 80 where number between 8 and 14");
        jdbc.update("update block set epoch = 2, epoch_slot = slot - 150 where number >= 15");
        String genesisNonce = "363498d1024f84bb39d3fa9593ce391483cb40d479b87233f868d6e57c3a400d";

        Checkpoint cp = processor.process(GENESIS, 15);

        // no VRF output in these blocks: every later nonce is the genesis nonce, carried forward
        List<Map<String, Object>> rows = jdbc.queryForList(
                "select epoch, encode(nonce, 'hex') nonce, slot, block from cexplorer.epoch_nonce order by epoch");
        assertThat(rows).containsExactly(
                Map.of("epoch", 0, "nonce", genesisNonce, "slot", 10L, "block", 1L),
                Map.of("epoch", 1, "nonce", genesisNonce, "slot", 80L, "block", 8L),
                Map.of("epoch", 2, "nonce", genesisNonce, "slot", 150L, "block", 15L));
        processor.process(cp, 20);
        assertThat(count("epoch_nonce")).isEqualTo(3);

        for (String table : List.of("multi_asset", "watched_asset_output", "watched_output", "watched_tx_in", "datum", "epoch_nonce",
                "recent_block")) {
            jdbc.update("delete from cexplorer." + table);
        }
        jdbc.update("delete from store_state");
        Checkpoint step = GENESIS;
        for (long b = 1; b <= 20; b++) {
            step = processor.process(step, b);
        }
        assertThat(jdbc.queryForList(
                "select epoch, encode(nonce, 'hex') nonce, slot, block from cexplorer.epoch_nonce order by epoch")).isEqualTo(rows);
    }

    /** A nonce that cannot be computed fails the whole batch: no nonce row, no side row, no checkpoint move. */
    @Test
    void nonceFailureLeavesNoPartialBatch() {
        // a TPraos epoch 1 from block 15, whose extra entropy row yaci has not written
        jdbc.update("update block set era = 5");
        jdbc.update("update block set epoch = 1, epoch_slot = slot - 150 where number >= 15");

        assertThatThrownBy(() -> processor.process(GENESIS, 20)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("epoch 1");
        assertThat(count("epoch_nonce") + count("multi_asset") + count("watched_asset_output") + count("recent_block")).isZero();
        assertThat(jdbc.queryForObject("select count(*) from store_state", Integer.class)).isZero();

        jdbc.update("insert into epoch_param (epoch, params) values (1, '{\"extra_entropy\":\"0,\"}'::jsonb)");
        assertThat(processor.process(GENESIS, 20).block()).isEqualTo(20);
        assertThat(jdbc.queryForList("select epoch from cexplorer.epoch_nonce order by epoch", Integer.class)).containsExactly(0, 1);
    }

    static NonceWriter nonceWriter(DriverManagerDataSource ds, DbSyncCompatProperties properties) {
        return new NonceWriter(ds, properties.getSchema(), PreviewNonceFixture.calculator(), PreviewNonceFixture.genesis());
    }

    /** The checkpoint at block {@code n}, stored as a worker that processed blocks 1..n would have left it. */
    private Checkpoint storedCheckpoint(long n) {
        Checkpoint cp = new Checkpoint(n, n * 10, blockHash(n));
        jdbc.update("insert into store_state (state_id, block, slot, block_hash, data) values ('dbsync_compat', ?, ?, ?, '{}')",
                cp.block(), cp.slot(), cp.blockHash());
        return cp;
    }

    private static String blockHash(long n) {
        return String.format("%064x", n);
    }
}
