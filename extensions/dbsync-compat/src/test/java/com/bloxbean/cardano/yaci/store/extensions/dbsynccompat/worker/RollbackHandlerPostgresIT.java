package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.DbSyncCompatProperties;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema.SchemaInstaller;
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
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Rollback by block hash. The old chain is seed-chain.sql (blocks 1-20) plus, past block 11, a mint of a watched-policy
 * unit, a watched output, a watched-address output with an inline datum and a spend of earlier watched outputs; block
 * 15 starts epoch 1. A fork then replaces blocks 12-20 with other hashes and other content.
 */
@Testcontainers(disabledWithoutDocker = true)
class RollbackHandlerPostgresIT {

    private static final String YACI_SCHEMA = "yaci_store";
    private static final String WATCHED_ADDRESS = "addr_test1watched";
    private static final String P = "aa".repeat(28);
    private static final Checkpoint GENESIS = new Checkpoint(0, 0, null);
    private static final String ORPHAN_DATUM = "d87a80"; // inline datum of an old-chain output in block 13

    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16");

    private DriverManagerDataSource yaciDs;
    private JdbcTemplate jdbc;
    private RangeProcessor processor;
    private RollbackHandler handler;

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
        properties.setWatchPolicies(List.of(P));
        new SchemaInstaller(yaciDs, properties).install();
        try (Connection c = yaciDs.getConnection()) {
            ScriptUtils.executeSqlScript(c, new ClassPathResource("seed-chain.sql"));
        }
        jdbc = new JdbcTemplate(yaciDs);
        processor = new RangeProcessor(yaciDs, properties);
        handler = new RollbackHandler(yaciDs, properties);
        seedOldChainTail();
    }

    @Test
    void deepRollbackAcrossEpochBoundary() {
        Checkpoint cp = processor.process(GENESIS, 20);
        seedNonces(true);
        // the old chain left side rows past the fork point in every table
        assertThat(countWhere("watched_asset_output", "block > 11")).isEqualTo(1);
        assertThat(countWhere("watched_tx_in", "block > 11")).isEqualTo(2);
        assertThat(countWhere("multi_asset", "first_block > 11")).isEqualTo(1);
        assertThat(countWhere("epoch_nonce", "block > 11")).isEqualTo(1);
        assertThat(countWhere("datum", "hash = decode('" + inlineDatumHash(ORPHAN_DATUM) + "', 'hex')")).isEqualTo(1);

        forkAt12();
        Optional<Checkpoint> fork = handler.check(cp);

        assertThat(fork).contains(new Checkpoint(11, 110, blockHash(11)));
        assertThat(countWhere("watched_asset_output", "block > 11")).isZero();
        assertThat(countWhere("watched_tx_in", "block > 11")).isZero();
        assertThat(countWhere("multi_asset", "first_block > 11")).isZero();
        assertThat(jdbc.queryForList("select epoch from cexplorer.epoch_nonce order by epoch", Integer.class)).containsExactly(0);
        // rows at or before the fork are kept, datums are never deleted
        assertThat(countWhere("watched_asset_output", "true")).isEqualTo(3);
        assertThat(countWhere("watched_tx_in", "true")).isEqualTo(2);
        assertThat(countWhere("multi_asset", "true")).isEqualTo(4);
        assertThat(countWhere("datum", "hash = decode('" + inlineDatumHash(ORPHAN_DATUM) + "', 'hex')")).isEqualTo(1);
        // the checkpoint and recent_block moved back to the fork in the same transaction
        assertThat(jdbc.queryForMap("select block, slot, block_hash from store_state where state_id = 'dbsync_compat'"))
                .containsEntry("block", 11L).containsEntry("slot", 110L).containsEntry("block_hash", blockHash(11));
        assertThat(recentHashes()).isEqualTo(pairs(1, 11));

        Checkpoint caughtUp = processor.process(fork.get(), 20);
        Map<String, List<Map<String, Object>>> afterRollback = sideTables();
        Map<String, Object> stateAfterRollback = state();

        // a fresh run over the new chain, with the nonce rows the nonce writer would have made up to the fork
        reset();
        seedNonces(false);
        Checkpoint fresh = processor.process(GENESIS, 20);

        assertThat(caughtUp).isEqualTo(fresh).isEqualTo(new Checkpoint(20, 200, newHash(20)));
        Map<String, List<Map<String, Object>>> freshTables = sideTables();
        for (String table : List.of("multi_asset", "watched_asset_output", "watched_tx_in", "epoch_nonce", "recent_block")) {
            assertThat(afterRollback.get(table)).as(table).isEqualTo(freshTables.get(table));
        }
        // datum: the fresh run's rows plus the orphan of the old chain, which a rollback leaves
        List<Map<String, Object>> datumsWithoutOrphan = new ArrayList<>(afterRollback.get("datum"));
        assertThat(datumsWithoutOrphan.removeIf(d -> d.get("h").equals(inlineDatumHash(ORPHAN_DATUM)))).isTrue();
        assertThat(datumsWithoutOrphan).isEqualTo(freshTables.get("datum"));
        assertThat(stateAfterRollback).isEqualTo(state());
        assertThat(recentHashes()).hasSize(20).last().isEqualTo(List.of(20L, newHash(20)));
        // the new chain's content really is in the rebuilt tables: c1 minted in block 12 before a1 in block 14
        assertThat(jdbc.queryForList("select encode(name, 'hex') from cexplorer.multi_asset where id > 4 order by id", String.class))
                .containsExactly("c1", "a1");
    }

    @Test
    void noRollback() {
        Checkpoint cp = processor.process(GENESIS, 20);
        seedNonces(true);
        Map<String, List<Map<String, Object>>> before = sideTables();
        Map<String, Object> stateBefore = state();

        assertThat(handler.check(cp)).isEmpty();
        assertThat(handler.check(GENESIS)).isEmpty();

        assertThat(sideTables()).isEqualTo(before);
        assertThat(state()).isEqualTo(stateBefore);
    }

    @Test
    void checkpointBlockGoneFromYaci() {
        // yaci rolled back to block 11 and has re-synced only up to 15 on the new chain
        Checkpoint cp = processor.process(GENESIS, 20);
        seedNonces(true);
        forkAt12();
        jdbc.update("delete from block where number > 15");

        assertThat(handler.check(cp)).contains(new Checkpoint(11, 110, blockHash(11)));
        assertThat(countWhere("watched_asset_output", "block > 11") + countWhere("watched_tx_in", "block > 11")
                + countWhere("multi_asset", "first_block > 11") + countWhere("epoch_nonce", "block > 11")).isZero();
        assertThat(recentHashes()).isEqualTo(pairs(1, 11));
    }

    @Test
    void shallowRollbackFindsTheHighestMatchingBlock() {
        Checkpoint cp = processor.process(GENESIS, 20);
        jdbc.update("update block set hash = 'e' || substr(hash, 2) where number = 20");

        assertThat(handler.check(cp)).contains(new Checkpoint(19, 190, blockHash(19)));
        assertThat(recentHashes()).isEqualTo(pairs(1, 19));
        assertThat(countWhere("watched_tx_in", "true")).isEqualTo(4);
    }

    @Test
    void noMatchingHashFallsBackToAFullRebuild() {
        Checkpoint cp = processor.process(GENESIS, 20);
        seedNonces(true);
        jdbc.update("update block set hash = 'e' || substr(hash, 2)");

        assertThat(handler.check(cp)).contains(GENESIS);
        assertThat(countWhere("watched_asset_output", "true") + countWhere("watched_tx_in", "true")
                + countWhere("multi_asset", "true") + countWhere("epoch_nonce", "true")).isZero();
        assertThat(countWhere("datum", "true")).isEqualTo(4);
        assertThat(jdbc.queryForMap("select block, slot, block_hash from store_state where state_id = 'dbsync_compat'"))
                .containsEntry("block", 0L).containsEntry("slot", 0L).containsEntry("block_hash", null);
        assertThat(recentHashes()).isEmpty();
    }

    @Test
    void processRejectsAForkThatHappensAfterCheck() {
        Checkpoint cp = processor.process(GENESIS, 20);
        assertThat(handler.check(cp)).isEmpty();
        // yaci rolls back below the checkpoint between check() and process(), then syncs past it
        forkAt12();
        jdbc.update("insert into block (hash, number, slot, epoch, epoch_slot, block_time, no_of_txs, era) "
                + "values (?, 21, 210, 1, 210, 1021, 0, 6)", newHash(21));
        Map<String, List<Map<String, Object>>> before = sideTables();
        Map<String, Object> stateBefore = state();

        assertThatThrownBy(() -> processor.process(cp, 21)).isInstanceOf(ChainMovedException.class);
        assertThat(sideTables()).isEqualTo(before);
        assertThat(state()).isEqualTo(stateBefore);

        // the same window after check() returned a fork: yaci moves again below the fork point
        Checkpoint fork = handler.check(cp).orElseThrow();
        assertThat(fork.block()).isEqualTo(11);
        jdbc.update("update block set hash = 'e' || substr(hash, 2) where number = 11");
        Map<String, List<Map<String, Object>>> atFork = sideTables();
        assertThatThrownBy(() -> processor.process(fork, 21)).isInstanceOf(ChainMovedException.class);
        assertThat(sideTables()).isEqualTo(atFork);

        // back through check(): the fork is now 10, and processing from there succeeds
        Checkpoint fork2 = handler.check(fork).orElseThrow();
        assertThat(fork2).isEqualTo(new Checkpoint(10, 100, blockHash(10)));
        assertThat(processor.process(fork2, 21).blockHash()).isEqualTo(newHash(21));
    }

    @Test
    void recentHashListIsCappedAndKeepsOtherKeys() {
        jdbc.update("insert into block (hash, number, slot, epoch, epoch_slot, block_time, no_of_txs, era) "
                + "select lpad(to_hex(n), 64, '0'), n, n * 10, 0, n * 10, 1000 + n, 0, 6 from generate_series(21, 2300) n");
        jdbc.update("insert into store_state (state_id, block, slot, data) values ('dbsync_compat', 0, 0, '{\"keep\":1}')");

        Checkpoint cp = processor.process(GENESIS, 2000);
        assertThat(recentHashes()).isEqualTo(pairs(1, 2000));
        processor.process(cp, 2300);

        assertThat(recentHashes()).isEqualTo(pairs(141, 2300));
        assertThat(jdbc.queryForObject("select count(*) from cexplorer.recent_block", Integer.class)).isEqualTo(2160);
        assertThat(jdbc.queryForObject("select data from store_state where state_id = 'dbsync_compat'", String.class))
                .isEqualTo("{\"keep\":1}");
    }

    // --- chain fixtures ---------------------------------------------------------------------------------------

    /** Old chain past block 11: block 15 starts epoch 1; A (block 13) mints aa..a1; B (block 16) spends T2#0 and A#0. */
    private void seedOldChainTail() {
        jdbc.update("update block set epoch = 1, epoch_slot = slot - 150 where number >= 15");
        String a = "a1".repeat(32);
        String b = "b1".repeat(32);
        insertTx(a, 13, 0, blockHash(13));
        insertTx(b, 16, 0, blockHash(16));
        insertMint(a, 13, "a1", 3);
        insertOutput(a, 0, 13, "addr_test1other", "[{\"unit\":\"lovelace\",\"quantity\":1},{\"unit\":\"" + P + "a1\",\"quantity\":3}]", null);
        insertOutput(a, 1, 13, WATCHED_ADDRESS, "[{\"unit\":\"lovelace\",\"quantity\":2}]", ORPHAN_DATUM);
        insertSpend("21".repeat(32), 0, 16, blockHash(16), b);
        insertSpend(a, 0, 16, blockHash(16), b);
    }

    /**
     * yaci's rollback to block 11 and the new chain 12-20 with new hashes: epoch 1 now starts at block 14; C (block
     * 12) mints aa..c1, E (block 14) mints aa..a1, D (block 17) spends T1c#0 (watched address) and C#0.
     */
    private void forkAt12() {
        jdbc.update("delete from tx_input where spent_at_block > 11");
        jdbc.update("delete from address_utxo where block > 11");
        jdbc.update("delete from assets where block > 11");
        jdbc.update("delete from transaction where block > 11");
        jdbc.update("delete from datum where slot > 110");
        jdbc.update("delete from block where number > 11");
        jdbc.update("insert into block (hash, number, slot, epoch, epoch_slot, block_time, no_of_txs, era) "
                + "select 'f' || lpad(to_hex(n), 63, '0'), n, n * 10, case when n >= 14 then 1 else 0 end, n * 10, 1000 + n, 0, 6 "
                + "from generate_series(12, 20) n");
        String c = "c1".repeat(32);
        String d = "d1".repeat(32);
        String e = "e1".repeat(32);
        insertTx(c, 12, 0, newHash(12));
        insertTx(e, 14, 0, newHash(14));
        insertTx(d, 17, 0, newHash(17));
        insertMint(c, 12, "c1", 5);
        insertMint(e, 14, "a1", 8);
        insertOutput(c, 0, 12, "addr_test1other", "[{\"unit\":\"lovelace\",\"quantity\":1},{\"unit\":\"" + P + "c1\",\"quantity\":5}]", null);
        insertOutput(c, 1, 12, WATCHED_ADDRESS, "[{\"unit\":\"lovelace\",\"quantity\":2}]", "182c");
        insertOutput(e, 0, 14, "addr_test1other", "[{\"unit\":\"lovelace\",\"quantity\":1},{\"unit\":\"" + P + "a1\",\"quantity\":8}]", null);
        insertSpend("13".repeat(32), 0, 17, newHash(17), d);
        insertSpend(c, 0, 17, newHash(17), d);
    }

    /** Nonce rows as the nonce writer would leave them: epoch 0 (boundary block 1) and, on the old chain, epoch 1 (block 15). */
    private void seedNonces(boolean withEpoch1) {
        jdbc.update("insert into cexplorer.epoch_nonce (epoch, nonce, slot, block) values (0, decode('00', 'hex'), 10, 1)");
        if (withEpoch1) {
            jdbc.update("insert into cexplorer.epoch_nonce (epoch, nonce, slot, block) values (1, decode('01', 'hex'), 150, 15)");
        }
    }

    private void insertTx(String hash, long block, int txIndex, String blockHash) {
        jdbc.update("insert into transaction (tx_hash, block, tx_index, slot, block_hash, invalid) values (?, ?, ?, ?, ?, false)",
                hash, block, txIndex, block * 10, blockHash);
    }

    private void insertMint(String tx, long block, String name, long quantity) {
        jdbc.update("insert into assets (id, slot, tx_hash, policy, asset_name, unit, fingerprint, quantity, mint_type, block, tx_index) "
                + "values (gen_random_uuid(), ?, ?, ?, ?, ?, ?, ?, 'MINT', ?, 0)",
                block * 10, tx, P, name, P + name, "asset1" + name + block, quantity, block);
    }

    private void insertOutput(String tx, int index, long block, String address, String amounts, String inlineDatum) {
        jdbc.update("insert into address_utxo (tx_hash, output_index, block, tx_index, slot, owner_addr, lovelace_amount, amounts, "
                        + "inline_datum, is_collateral_return) values (?, ?, ?, 0, ?, ?, 1, ?::jsonb, ?, false)",
                tx, index, block, block * 10, address, amounts, inlineDatum);
    }

    private void insertSpend(String tx, int index, long block, String blockHash, String spender) {
        jdbc.update("insert into tx_input (tx_hash, output_index, spent_at_slot, spent_at_block, spent_at_block_hash, spent_tx_hash) "
                + "values (?, ?, ?, ?, ?, ?)", tx, index, block * 10, block, blockHash, spender);
    }

    // --- helpers ----------------------------------------------------------------------------------------------

    private void reset() {
        for (String t : List.of("multi_asset", "watched_asset_output", "watched_tx_in", "datum", "epoch_nonce", "recent_block")) {
            jdbc.update("delete from cexplorer." + t);
        }
        jdbc.update("delete from store_state");
    }

    private Map<String, List<Map<String, Object>>> sideTables() {
        Map<String, List<Map<String, Object>>> tables = new LinkedHashMap<>();
        tables.put("multi_asset", jdbc.queryForList("select id, encode(policy, 'hex') p, encode(name, 'hex') n, fingerprint, "
                + "first_block, first_slot from cexplorer.multi_asset order by id"));
        tables.put("watched_asset_output", jdbc.queryForList("select * from cexplorer.watched_asset_output order by id"));
        tables.put("watched_tx_in", jdbc.queryForList("select * from cexplorer.watched_tx_in order by tx_out_id, tx_out_index"));
        tables.put("datum", jdbc.queryForList("select encode(hash, 'hex') h, value::text v, encode(bytes, 'hex') b, cbor_md5 "
                + "from cexplorer.datum order by hash"));
        tables.put("epoch_nonce", jdbc.queryForList("select epoch, encode(nonce, 'hex') nonce, slot, block "
                + "from cexplorer.epoch_nonce order by epoch"));
        tables.put("recent_block", jdbc.queryForList("select block, hash from cexplorer.recent_block order by block"));
        return tables;
    }

    private Map<String, Object> state() {
        return jdbc.queryForMap("select block, slot, block_hash, data from store_state where state_id = 'dbsync_compat'");
    }

    private List<List<Object>> recentHashes() {
        List<List<Object>> pairs = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList("select block, hash from cexplorer.recent_block order by block")) {
            pairs.add(List.of(((Number) r.get("block")).longValue(), r.get("hash")));
        }
        return pairs;
    }

    /** (n, hash) for blocks lo..hi as yaci has them now. */
    private List<List<Object>> pairs(long lo, long hi) {
        List<List<Object>> pairs = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList("select number, hash from block where number between ? and ? order by number", lo, hi)) {
            pairs.add(List.of(((Number) r.get("number")).longValue(), r.get("hash")));
        }
        assertThat(pairs).hasSize((int) (hi - lo + 1));
        return pairs;
    }

    private int countWhere(String table, String condition) {
        return jdbc.queryForObject("select count(*) from cexplorer." + table + " where " + condition, Integer.class);
    }

    private static String inlineDatumHash(String cborHex) {
        return HexFormat.of().formatHex(Blake2bUtil.blake2bHash256(HexFormat.of().parseHex(cborHex)));
    }

    private static String blockHash(long n) {
        return String.format("%064x", n);
    }

    private static String newHash(long n) {
        return "f" + String.format("%063x", n);
    }
}
