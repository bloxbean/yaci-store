package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker;

import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.DbSyncCompatProperties;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.YaciSparseColumns;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.model.Ids;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema.SchemaInstaller;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Watch-list changes between runs: an added identifier is backfilled up to the checkpoint so the side tables equal a
 * fresh run with the new list; a removed one is purged (datums stay); an unchanged list writes nothing.
 */
@Testcontainers(disabledWithoutDocker = true)
class WatchListSyncPostgresIT {

    private static final String YACI_SCHEMA = "yaci_store";
    private static final String WATCHED = "addr_test1watched";
    private static final String OTHER2 = "addr_test1other2";
    private static final String P = "aa".repeat(28);
    private static final String Q = "bb".repeat(28);
    private static final String TQ1 = "41".repeat(32);
    private static final String TQ2 = "42".repeat(32);
    private static final Checkpoint GENESIS = new Checkpoint(0, 0, null);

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
        new SchemaInstaller(yaciDs, props(List.of(WATCHED), List.of(P))).install();
        try (Connection c = yaciDs.getConnection()) {
            ScriptUtils.executeSqlScript(c, new ClassPathResource("seed-chain.sql"));
        }
        jdbc = new JdbcTemplate(yaciDs);
        seedQOnlyOutputs();
    }

    /**
     * Outputs that hold only bb..02 (policy Q): TQ1#0 in block 4 with an inline datum, spent in block 6; TQ2#0 in
     * block 12 with a datum by hash, spent in block 14.
     */
    private void seedQOnlyOutputs() {
        String sp1 = "61".repeat(32);
        String sp2 = "62".repeat(32);
        jdbc.update("insert into transaction (tx_hash, block, tx_index, slot, invalid) values "
                + "(?, 4, 0, 40, false), (?, 6, 0, 60, false), (?, 12, 0, 120, false), (?, 14, 0, 140, false)",
                TQ1, sp1, TQ2, sp2);
        String amounts = "[{\"unit\":\"lovelace\",\"quantity\":1},{\"unit\":\"" + Q + "02\",\"quantity\":2}]";
        jdbc.update("insert into address_utxo (tx_hash, output_index, block, tx_index, slot, owner_addr, lovelace_amount, "
                + "amounts, data_hash, inline_datum) values "
                + "(?, 0, 4, 0, 40, 'addr_test1other', 1, ?::jsonb, null, 'd87a80'), "
                + "(?, 0, 12, 0, 120, 'addr_test1other', 1, ?::jsonb, ?, null)", TQ1, amounts, TQ2, amounts, "d5".repeat(32));
        jdbc.update("insert into datum (hash, datum, created_at_tx, slot) values (?, '1805', ?, 120)", "d5".repeat(32), TQ2);
        jdbc.update("insert into tx_input (tx_hash, output_index, spent_at_slot, spent_at_block, spent_at_block_hash, spent_tx_hash) "
                + "values (?, 0, 60, 6, lpad(to_hex(6), 64, '0'), ?), (?, 0, 140, 14, lpad(to_hex(14), 64, '0'), ?)",
                TQ1, sp1, TQ2, sp2);
    }

    @ParameterizedTest(name = "sparse yaci columns NULL: {0}")
    @ValueSource(booleans = {false, true})
    void addedPolicyIsBackfilled(boolean sparse) {
        sparse(sparse);
        DbSyncCompatProperties onlyP = props(List.of(WATCHED), List.of(P));
        DbSyncCompatProperties pAndQ = props(List.of(WATCHED), List.of(P, Q));
        run(onlyP, 8);
        jdbc.update("update store_state set data = (data::jsonb || '{\"keep\":1}')::text");
        assertThat(count("watched_asset_output where ident = 2")).isZero();

        WatchListSync sync = new WatchListSync(yaciDs, pAndQ);
        assertThat(sync.needsSync()).isTrue();
        sync.sync();
        assertThat(sync.needsSync()).isFalse();

        // Q's rows up to the checkpoint: T1#0 (bb..02 at position 1, next to P's aa..01) and TQ1#0, and TQ1#0's spend
        // and inline datum; nothing of block 12 or later
        long t1o0 = Ids.txOutId(2, 0, 0);
        long tq1o0 = Ids.txOutId(4, 0, 0);
        assertThat(jdbc.queryForList("select tx_out_id, position from cexplorer.watched_asset_output where ident = 2 order by id"))
                .containsExactly(Map.of("tx_out_id", t1o0, "position", 1), Map.of("tx_out_id", tq1o0, "position", 1));
        assertThat(count("watched_tx_in where tx_out_id = " + Ids.txId(4, 0))).isEqualTo(1);
        assertThat(count("watched_output where tx_out_id = " + tq1o0)).isEqualTo(1);
        assertThat(count("datum where bytes = '\\xd87a80'")).isEqualTo(1);
        assertThat(count("watched_asset_output where block > 8") + count("watched_output where block > 8")
                + count("watched_tx_in where block > 8")).isZero();
        assertThat(spendsWithoutWatchedOutput()).isZero();
        Map<String, Object> state = jdbc.queryForMap("select block, block_hash, data::jsonb ->> 'keep' keep from store_state");
        assertThat(state).containsEntry("block", 8L).containsEntry("block_hash", blockHash(8)).containsEntry("keep", "1");

        Map<String, List<Map<String, Object>>> backfilled = sideTables();
        assertThat(backfilled).isEqualTo(freshRun(pAndQ, 8));

        // carrying on with both policies ends where a fresh run with both does
        reloadInto(backfilled, storeState());
        new RangeProcessor(yaciDs, pAndQ, RangeProcessorPostgresIT.nonceWriter(yaciDs, pAndQ))
                .process(new CheckpointStore(yaciDs, "cexplorer").load(), 20);
        Map<String, List<Map<String, Object>>> continued = sideTables();
        assertThat(continued).isEqualTo(freshRun(pAndQ, 20));
    }

    /**
     * The backfill reads in slices of worker.batch-blocks blocks, so the heap holds one slice's rows at a time; the
     * slices behave like batches and the result still equals a fresh run.
     */
    @Test
    void backfillInSlicesEqualsAFreshRun() {
        DbSyncCompatProperties onlyP = props(List.of(WATCHED), List.of(P));
        DbSyncCompatProperties pAndQ = props(List.of(WATCHED), List.of(P, Q));
        pAndQ.setWorkerBatchBlocks(3);
        run(onlyP, 8);
        List<List<Long>> slices = new ArrayList<>();

        recordingSync(pAndQ, slices).sync();

        assertThat(slices).containsExactly(List.of(1L, 3L), List.of(4L, 6L), List.of(7L, 8L));
        assertThat(count("watched_asset_output where ident = 2")).isEqualTo(2);
        assertThat(sideTables()).isEqualTo(freshRun(pAndQ, 8));
    }

    /**
     * A Q-only output whose by-hash datum CBOR first reaches yaci in a later slice (still at or before the
     * checkpoint) gets its datum through the late-datum lookup limited to the added policy.
     */
    @ParameterizedTest(name = "sparse yaci columns NULL: {0}")
    @ValueSource(booleans = {false, true})
    void lateDatumOfAnAddedPolicyOutputIsBackfilled(boolean sparse) {
        String tq3 = "43".repeat(32);
        String d6 = "d6".repeat(32);
        jdbc.update("insert into transaction (tx_hash, block, tx_index, slot, invalid) values (?, 5, 1, 50, false)", tq3);
        jdbc.update("insert into address_utxo (tx_hash, output_index, block, tx_index, slot, owner_addr, lovelace_amount, "
                + "amounts, data_hash) values (?, 0, 5, 1, 50, 'addr_test1other', 1, ?::jsonb, ?)", tq3,
                "[{\"unit\":\"lovelace\",\"quantity\":1},{\"unit\":\"" + Q + "02\",\"quantity\":3}]", d6);
        // CBOR of d6..d6 (the int 7) first seen in block 7, in a transaction that creates no output
        jdbc.update("insert into transaction (tx_hash, block, tx_index, slot, invalid) values (?, 7, 1, 70, false)", "72".repeat(32));
        jdbc.update("insert into datum (hash, datum, created_at_tx, slot) values (?, '07', ?, 70)", d6, "72".repeat(32));
        sparse(sparse);
        DbSyncCompatProperties onlyP = props(List.of(WATCHED), List.of(P));
        DbSyncCompatProperties pAndQ = props(List.of(WATCHED), List.of(P, Q));
        pAndQ.setWorkerBatchBlocks(2);
        run(onlyP, 8);
        List<List<Long>> slices = new ArrayList<>();

        recordingSync(pAndQ, slices).sync();

        // the output is in slice 5..6, its datum's CBOR in slice 7..8
        assertThat(slices).contains(List.of(5L, 6L), List.of(7L, 8L));
        assertThat(jdbc.queryForMap("select value = '{\"int\":7}'::jsonb as ok, encode(bytes, 'hex') as bytes "
                + "from cexplorer.datum where hash = decode(?, 'hex')", d6))
                .containsEntry("ok", true).containsEntry("bytes", "07");
        assertThat(sideTables()).isEqualTo(freshRun(pAndQ, 8));
    }

    /** A WatchListSync whose WatchedRows records the block range of every slice it reads. */
    private WatchListSync recordingSync(DbSyncCompatProperties properties, List<List<Long>> slices) {
        return new WatchListSync(yaciDs, properties, (jdbcTemplate, schema) -> new WatchedRows(jdbcTemplate, schema) {
            @Override
            int insertAssetOutputs(Range r, Scope scope) {
                slices.add(List.of(r.fromBlock(), r.toBlock()));
                return super.insertAssetOutputs(r, scope);
            }
        });
    }

    @Test
    void addedAddressIsBackfilled() {
        DbSyncCompatProperties before = props(List.of(WATCHED), List.of(P));
        DbSyncCompatProperties after = props(List.of(WATCHED, OTHER2), List.of(P));
        run(before, 20);

        new WatchListSync(yaciDs, after).sync();

        // U0#0 (other2) spent by T3 in block 5; Tz#0's inline datum 182b
        assertThat(count("watched_tx_in where tx_out_id = " + Ids.txId(1, 0))).isEqualTo(1);
        assertThat(count("watched_output where tx_out_id in (" + Ids.txOutId(1, 0, 0) + ", " + Ids.txOutId(3, 0, 0) + ")"))
                .isEqualTo(2);
        assertThat(count("datum where bytes = '\\x182b'")).isEqualTo(1);
        assertThat(sideTables()).isEqualTo(freshRun(after, 20));
    }

    @ParameterizedTest(name = "sparse yaci columns NULL: {0}")
    @ValueSource(booleans = {false, true})
    void removedAddressIsPurged(boolean sparse) {
        // TP#0 is at the address being removed and holds a watched asset: it stays a watched output
        String tp = "44".repeat(32);
        jdbc.update("insert into transaction (tx_hash, block, tx_index, slot, invalid) values (?, 8, 0, 80, false)", tp);
        jdbc.update("insert into address_utxo (tx_hash, output_index, block, tx_index, slot, owner_addr, lovelace_amount, amounts) "
                + "values (?, 0, 8, 0, 80, ?, 1, ?::jsonb)", tp, OTHER2,
                "[{\"unit\":\"lovelace\",\"quantity\":1},{\"unit\":\"" + P + "03\",\"quantity\":1}]");
        sparse(sparse);
        DbSyncCompatProperties before = props(List.of(WATCHED, OTHER2), List.of(P));
        DbSyncCompatProperties after = props(List.of(WATCHED), List.of(P));
        run(before, 20);
        List<Map<String, Object>> datumsBefore = sideTables().get("datum");
        assertThat(count("watched_tx_in where tx_out_id = " + Ids.txId(1, 0))).isEqualTo(1);

        new WatchListSync(yaciDs, after).sync();

        assertThat(count("watched_tx_in where tx_out_id = " + Ids.txId(1, 0))).isZero();
        // U0#0 and Tz#0 (other2 only) are no longer watched outputs; TP#0 (other2, watched asset) stays
        assertThat(count("watched_output where tx_out_id in (" + Ids.txOutId(1, 0, 0) + ", " + Ids.txOutId(3, 0, 0) + ")"))
                .isZero();
        assertThat(count("watched_output where tx_out_id = " + Ids.txOutId(8, 0, 0))).isEqualTo(1);
        assertThat(spendsWithoutWatchedOutput()).isZero();
        // T1#1 (still a watched address) and T1#0 (still a watched asset) keep their spends
        assertThat(count("watched_tx_in where tx_out_id = " + Ids.txId(2, 0))).isEqualTo(2);
        Map<String, List<Map<String, Object>>> purged = sideTables();
        assertThat(purged.get("datum")).isEqualTo(datumsBefore);
        Map<String, List<Map<String, Object>>> fresh = freshRun(after, 20);
        purged.remove("datum");
        fresh.remove("datum");
        assertThat(purged).isEqualTo(fresh);
    }

    @Test
    void removedPolicyIsPurged() {
        DbSyncCompatProperties before = props(List.of(WATCHED), List.of(P, Q));
        DbSyncCompatProperties after = props(List.of(WATCHED), List.of(Q));
        run(before, 20);
        List<Map<String, Object>> datumsBefore = sideTables().get("datum");

        new WatchListSync(yaciDs, after).sync();

        // T1#0 held both: its P row goes, its Q row and its spend stay
        assertThat(jdbc.queryForList("select ident from cexplorer.watched_asset_output where tx_out_id = ?", Long.class,
                Ids.txOutId(2, 0, 0))).containsExactly(2L);
        assertThat(count("watched_tx_in where tx_out_id = " + Ids.txId(2, 0) + " and tx_out_index = 0")).isEqualTo(1);
        assertThat(count("multi_asset")).isEqualTo(4);
        // T1#0 stays (Q); T2#0 and T9#0 held only P at an unwatched address
        assertThat(count("watched_output where tx_out_id = " + Ids.txOutId(2, 0, 0))).isEqualTo(1);
        assertThat(count("watched_output where tx_out_id in (" + Ids.txOutId(3, 1, 0) + ", " + Ids.txOutId(9, 0, 0) + ")"))
                .isZero();
        assertThat(spendsWithoutWatchedOutput()).isZero();
        Map<String, List<Map<String, Object>>> purged = sideTables();
        assertThat(purged.get("datum")).isEqualTo(datumsBefore);
        Map<String, List<Map<String, Object>>> fresh = freshRun(after, 20);
        purged.remove("datum");
        fresh.remove("datum");
        assertThat(purged).isEqualTo(fresh);
    }

    @Test
    void unchangedListDoesNothing() {
        DbSyncCompatProperties onlyP = props(List.of(" " + WATCHED), List.of(P.toUpperCase()));
        run(onlyP, 20);
        Map<String, List<Map<String, Object>>> tables = sideTables();
        Map<String, Object> state = storeState();

        // the same list, normalised: other order, case and duplicates do not count as a change
        WatchListSync sync = new WatchListSync(yaciDs, props(List.of(WATCHED, WATCHED), List.of(P)));
        assertThat(sync.needsSync()).isFalse();
        sync.sync();

        assertThat(sideTables()).isEqualTo(tables);
        assertThat(storeState()).isEqualTo(state);
    }

    @Test
    void firstStartStoresTheListAndBackfillsNothing() {
        DbSyncCompatProperties onlyP = props(List.of(WATCHED), List.of(P));
        WatchListSync sync = new WatchListSync(yaciDs, onlyP);
        assertThat(sync.needsSync()).isTrue();

        sync.sync();

        assertThat(sync.needsSync()).isFalse();
        Map<String, Object> state = jdbc.queryForMap("select block, data::jsonb -> 'watchList' list, "
                + "length(data::jsonb ->> 'watchFingerprint') fp from store_state where state_id = 'dbsync_compat'");
        assertThat(state.get("block")).isNull();
        assertThat(state.get("fp")).isEqualTo(64);
        assertThat(state.get("list").toString()).isEqualTo("{\"policies\": [\"" + P + "\"], \"addresses\": [\"" + WATCHED + "\"]}");
        assertThat(count("watched_asset_output") + count("watched_output") + count("watched_tx_in") + count("datum")).isZero();

        // then the first batch starts from genesis and keeps the list
        new RangeProcessor(yaciDs, onlyP, RangeProcessorPostgresIT.nonceWriter(yaciDs, onlyP)).process(GENESIS, 20);
        assertThat(jdbc.queryForObject("select data::jsonb ->> 'watchFingerprint' from store_state", String.class)).hasSize(64);
        assertThat(sync.needsSync()).isFalse();
    }

    @Test
    void checkpointNoLongerOnYaciChainIsRejected() {
        DbSyncCompatProperties onlyP = props(List.of(WATCHED), List.of(P));
        run(onlyP, 8);
        Map<String, List<Map<String, Object>>> tables = sideTables();
        Map<String, Object> state = storeState();
        jdbc.update("update block set hash = 'e' || substr(hash, 2) where number = 8");

        WatchListSync sync = new WatchListSync(yaciDs, props(List.of(WATCHED), List.of(P, Q)));
        assertThatThrownBy(sync::sync).isInstanceOf(ChainMovedException.class);

        assertThat(sideTables()).isEqualTo(tables);
        assertThat(storeState()).isEqualTo(state);
        assertThat(sync.needsSync()).isTrue();
    }

    // ---- helpers ----

    private void sparse(boolean sparse) {
        if (sparse) {
            YaciSparseColumns.nullOut(jdbc);
        }
    }

    /** Syncs the list (first start) and processes from genesis to {@code toBlock}, as the worker would. */
    private void run(DbSyncCompatProperties properties, long toBlock) {
        new WatchListSync(yaciDs, properties).sync();
        new RangeProcessor(yaciDs, properties, RangeProcessorPostgresIT.nonceWriter(yaciDs, properties))
                .process(GENESIS, toBlock);
    }

    /** The side tables of a fresh run with {@code properties}; the current side tables and store_state are put back. */
    private Map<String, List<Map<String, Object>>> freshRun(DbSyncCompatProperties properties, long toBlock) {
        Map<String, List<Map<String, Object>>> saved = sideTables();
        Map<String, Object> state = storeState();
        clear();
        run(properties, toBlock);
        Map<String, List<Map<String, Object>>> fresh = sideTables();
        reloadInto(saved, state);
        return fresh;
    }

    private void clear() {
        for (String t : List.of("multi_asset", "watched_asset_output", "watched_output", "watched_tx_in", "datum", "recent_block",
                "epoch_nonce")) {
            jdbc.update("delete from cexplorer." + t);
        }
        jdbc.update("delete from store_state");
    }

    /** Puts back a dump taken with {@link #sideTables()} and {@link #storeState()}. */
    private void reloadInto(Map<String, List<Map<String, Object>>> tables, Map<String, Object> state) {
        clear();
        for (Map<String, Object> r : tables.get("multi_asset")) {
            jdbc.update("insert into cexplorer.multi_asset (id, policy, name, fingerprint, first_block, first_slot) "
                    + "values (?, decode(?, 'hex'), decode(?, 'hex'), ?, ?, ?)",
                    r.get("id"), r.get("p"), r.get("n"), r.get("fingerprint"), r.get("first_block"), r.get("first_slot"));
        }
        for (Map<String, Object> r : tables.get("watched_asset_output")) {
            jdbc.update("insert into cexplorer.watched_asset_output (tx_hash, output_index, position, ident, quantity, "
                    + "tx_out_id, id, block, slot) values (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    r.get("tx_hash"), r.get("output_index"), r.get("position"), r.get("ident"), r.get("quantity"),
                    r.get("tx_out_id"), r.get("id"), r.get("block"), r.get("slot"));
        }
        for (Map<String, Object> r : tables.get("watched_output")) {
            jdbc.update("insert into cexplorer.watched_output (tx_out_id, tx_id, tx_hash, output_index, block, slot, data_hash) "
                    + "values (?, ?, ?, ?, ?, ?, ?)", r.get("tx_out_id"), r.get("tx_id"), r.get("tx_hash"), r.get("output_index"),
                    r.get("block"), r.get("slot"), r.get("data_hash"));
        }
        for (Map<String, Object> r : tables.get("watched_tx_in")) {
            jdbc.update("insert into cexplorer.watched_tx_in (tx_in_id, tx_out_id, tx_out_index, block, slot) values (?, ?, ?, ?, ?)",
                    r.get("tx_in_id"), r.get("tx_out_id"), r.get("tx_out_index"), r.get("block"), r.get("slot"));
        }
        for (Map<String, Object> r : tables.get("datum")) {
            jdbc.update("insert into cexplorer.datum (hash, value, bytes, cbor_md5) values (decode(?, 'hex'), ?::jsonb, decode(?, 'hex'), ?)",
                    r.get("h"), r.get("v"), r.get("b"), r.get("cbor_md5"));
        }
        for (Map<String, Object> r : tables.get("recent_block")) {
            jdbc.update("insert into cexplorer.recent_block (block, hash) values (?, ?)", r.get("block"), r.get("hash"));
        }
        jdbc.update("insert into store_state (state_id, block, slot, block_hash, data, status, update_datetime) "
                        + "values (?, ?, ?, ?, ?, ?, ?)",
                state.get("state_id"), state.get("block"), state.get("slot"), state.get("block_hash"), state.get("data"),
                state.get("status"), state.get("update_datetime"));
    }

    private Map<String, List<Map<String, Object>>> sideTables() {
        Map<String, List<Map<String, Object>>> t = new LinkedHashMap<>();
        t.put("multi_asset", jdbc.queryForList("select id, encode(policy, 'hex') p, encode(name, 'hex') n, fingerprint, "
                + "first_block, first_slot from cexplorer.multi_asset order by id"));
        t.put("watched_asset_output", jdbc.queryForList("select * from cexplorer.watched_asset_output order by id"));
        t.put("watched_output", jdbc.queryForList("select * from cexplorer.watched_output order by tx_out_id"));
        t.put("watched_tx_in", jdbc.queryForList("select * from cexplorer.watched_tx_in order by tx_out_id, tx_out_index"));
        t.put("datum", jdbc.queryForList("select encode(hash, 'hex') h, value::text v, encode(bytes, 'hex') b, cbor_md5 "
                + "from cexplorer.datum order by hash"));
        t.put("recent_block", jdbc.queryForList("select * from cexplorer.recent_block order by block"));
        return t;
    }

    /** store_state's row, update_datetime included: a no-op must not write it. */
    private Map<String, Object> storeState() {
        return jdbc.queryForMap("select state_id, block, slot, block_hash, data, status, update_datetime from store_state "
                + "where state_id = 'dbsync_compat'");
    }

    /** Spends whose spent output has no watched_output row: always none. */
    private int spendsWithoutWatchedOutput() {
        return count("watched_tx_in i where not exists (select 1 from cexplorer.watched_output o "
                + "where o.tx_out_id = i.tx_out_id | (i.tx_out_index::bigint << 12))");
    }

    private int count(String tableAndWhere) {
        return jdbc.queryForObject("select count(*) from cexplorer." + tableAndWhere, Integer.class);
    }

    private static DbSyncCompatProperties props(List<String> addresses, List<String> policies) {
        DbSyncCompatProperties p = new DbSyncCompatProperties();
        p.setWatchAddresses(addresses);
        p.setWatchPolicies(policies);
        return p;
    }

    private static String blockHash(long n) {
        return String.format("%064x", n);
    }
}
