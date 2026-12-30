package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker;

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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Byron epoch boundary blocks (EBBs) as yaci stores them on mainnet: at the new epoch's first slot, with the same
 * number as the previous epoch's last main block, no transactions, and that block's hash as prev_hash.
 *
 * <p>Rules pinned here. The worker: a range of numbers covers every row of those numbers, and the block of a number
 * (checkpoint hash, recent_block, rollback) is its highest-slot row, the EBB when there is one. The block view: the
 * lowest-slot row of a number is its block and EBBs are not listed (db-sync lists them with block_no NULL), so
 * lookups by block_no, by id and by hash see one block per number.
 *
 * <p>yaci commits a number's main block before its EBB, and the worker may checkpoint in between: a checkpoint is on
 * yaci's chain while yaci has a row with its number and hash. The main row and the EBB of a number are equivalent
 * checkpoints (the EBB carries no data).
 *
 * <p>Chain: blocks 1-20, slot 10 * number, Byron. Block 10 (slot 100, epoch 0) is followed by the EBB of epoch 1, also
 * number 10, at slot 101. Each main block has one transaction whose output 0 is at the watched address and spends
 * the previous block's.
 */
@Testcontainers(disabledWithoutDocker = true)
class EpochBoundaryBlockPostgresIT {

    private static final String YACI_SCHEMA = "yaci_ebb";
    private static final String WATCHED = "addr_test1watched";
    private static final Checkpoint GENESIS = new Checkpoint(0, 0, null);
    private static final long EBB = 10;

    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16");

    private DriverManagerDataSource yaciDs;
    private JdbcTemplate jdbc;
    private DbSyncCompatProperties properties;
    private RangeProcessor processor;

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
        properties = new DbSyncCompatProperties();
        properties.setWatchAddresses(List.of(WATCHED));
        new SchemaInstaller(yaciDs, properties).install();
        jdbc = new JdbcTemplate(yaciDs);
        chain(1, 20, "");
        processor = new RangeProcessor(yaciDs, properties, RangeProcessorPostgresIT.nonceWriter(yaciDs, properties));
    }

    /** Main blocks {@code from..to} (and the EBB at number 10 when in range), one transaction each; {@code fork} tags hashes. */
    private void chain(long from, long to, String fork) {
        jdbc.update("insert into block (hash, number, slot, epoch, epoch_slot, prev_hash, no_of_txs, era) "
                + "select " + mainHash("n", fork) + ", n, n * 10, case when n <= 10 then 0 else 1 end, null, "
                + mainHash("n - 1", fork) + ", 1, 1 from generate_series(?, ?) n", from, to);
        if (from <= EBB && EBB <= to) {
            jdbc.update("insert into block (hash, number, slot, epoch, epoch_slot, prev_hash, no_of_txs, era) "
                    + "values (" + ebbHash(fork) + ", 10, 101, 1, null, " + mainHash("10", fork) + ", 0, 1)");
        }
        jdbc.update("insert into transaction (tx_hash, block, tx_index, slot, block_hash, invalid) "
                + "select " + txHash("n", fork) + ", n, 0, n * 10, " + mainHash("n", fork) + ", false "
                + "from generate_series(?, ?) n", from, to);
        jdbc.update("insert into address_utxo (tx_hash, output_index, block, slot, owner_addr, lovelace_amount, amounts) "
                + "select " + txHash("n", fork) + ", 0, n, n * 10, '" + WATCHED + "', 1000000, "
                + "'[{\"unit\":\"lovelace\",\"quantity\":1000000}]' from generate_series(?, ?) n", from, to);
        jdbc.update("insert into tx_input (tx_hash, output_index, spent_at_slot, spent_at_block, spent_tx_hash) "
                + "select " + txHash("n - 1", fork) + ", 0, n * 10, n, " + txHash("n", fork)
                + " from generate_series(?, ?) n where n > 1", from, to);
    }

    private static String mainHash(String n, String fork) {
        return "lpad('" + fork + "' || to_hex(" + n + "), 64, '0')";
    }

    private static String ebbHash(String fork) {
        return "rpad('ebb" + fork + "', 64, 'e')";
    }

    private static String txHash(String n, String fork) {
        return "md5('tx" + fork + "' || " + n + ") || md5('ty" + fork + "' || " + n + ")";
    }

    private String hashOf(String expr) {
        return jdbc.queryForObject("select " + expr, String.class);
    }

    @Test
    void aRangeCoversBothRowsOfTheNumber() {
        WatchedRows rows = new WatchedRows(jdbc, properties.getSchema());

        assertThat(rows.range(EBB, EBB)).hasValue(new WatchedRows.Range(EBB, EBB, 100, 101));
        assertThat(rows.range(5, EBB)).hasValue(new WatchedRows.Range(5, EBB, 50, 101));
        assertThat(rows.range(EBB, 12)).hasValue(new WatchedRows.Range(EBB, 12, 100, 120));
    }

    @Test
    void aBatchEndingOnTheNumberCheckpointsItsEbbAndTheNextBatchStartsFromIt() {
        Checkpoint cp = processor.process(GENESIS, EBB);

        assertThat(cp).isEqualTo(new Checkpoint(EBB, 101, hashOf(ebbHash(""))));
        assertThat(jdbc.queryForObject("select hash from cexplorer.recent_block where block = 10", String.class))
                .isEqualTo(hashOf(ebbHash("")));
        assertThat(new CheckpointStore(yaciDs, properties.getSchema()).yaciHash(EBB)).isEqualTo(hashOf(ebbHash("")));

        Checkpoint end = processor.process(cp, 20);
        assertThat(end.block()).isEqualTo(20);
        Map<String, List<Map<String, Object>>> split = sideTables();

        reset();
        processor.process(GENESIS, 20);
        assertThat(sideTables()).isEqualTo(split);
        assertThat(split.get("watched_output")).hasSize(20);
        assertThat(split.get("watched_tx_in")).hasSize(19);
    }

    @Test
    void aBatchStartingJustBeforeOrAfterTheNumberMatchesOneRun() {
        Checkpoint cp = processor.process(GENESIS, EBB - 1);
        cp = processor.process(cp, EBB);
        cp = processor.process(cp, EBB + 1);
        processor.process(cp, 20);
        Map<String, List<Map<String, Object>>> split = sideTables();

        reset();
        processor.process(GENESIS, 20);
        assertThat(sideTables()).isEqualTo(split);
    }

    /** yaci syncing Byron one block at a time: the worker checkpoints block 10 before its EBB is committed. */
    @Test
    void anEbbCommittedAfterTheCheckpointDoesNotStallTheWorker() {
        jdbc.update("delete from block where hash = " + ebbHash(""));
        Checkpoint cp = processor.process(GENESIS, EBB);
        assertThat(cp).isEqualTo(new Checkpoint(EBB, 100, hashOf(mainHash("10", ""))));
        jdbc.update("insert into block (hash, number, slot, epoch, epoch_slot, prev_hash, no_of_txs, era) "
                + "values (" + ebbHash("") + ", 10, 101, 1, null, " + mainHash("10", "") + ", 0, 1)");

        assertThat(new RollbackHandler(yaciDs, properties).check(cp)).isEmpty();
        // a watch-list change reads the checkpoint the same way
        DbSyncCompatProperties more = new DbSyncCompatProperties();
        more.setWatchAddresses(List.of(WATCHED, "addr_test1other"));
        new WatchListSync(yaciDs, more).sync();
        new WatchListSync(yaciDs, properties).sync();
        cp = processor.process(cp, EBB + 5);
        processor.process(cp, 20);
        Map<String, List<Map<String, Object>>> split = sideTables();

        reset();
        processor.process(GENESIS, 20);
        Map<String, List<Map<String, Object>>> one = sideTables();
        assertThat(split.get("watched_output")).isEqualTo(one.get("watched_output"));
        assertThat(split.get("watched_tx_in")).isEqualTo(one.get("watched_tx_in"));
        assertThat(split.get("checkpoint")).isEqualTo(one.get("checkpoint"));
        // recent_block keeps the main row the worker saw at 10: an equivalent checkpoint
        assertThat(split.get("recent_block")).hasSize(20);
    }

    /** Checkpoint at the main row, the EBB arrives, then yaci rolls back below the number. */
    @Test
    void aRollbackBelowTheNumberAfterALateEbbForksBelowIt() {
        jdbc.update("delete from block where hash = " + ebbHash(""));
        Checkpoint cp = processor.process(GENESIS, EBB);
        jdbc.update("insert into block (hash, number, slot, epoch, epoch_slot, prev_hash, no_of_txs, era) "
                + "values (" + ebbHash("") + ", 10, 101, 1, null, " + mainHash("10", "") + ", 0, 1)");
        cp = processor.process(cp, 20);
        yaciRollsBackAbove(8);
        chain(9, 15, "f");

        Checkpoint fork = new RollbackHandler(yaciDs, properties).check(cp).orElseThrow();

        assertThat(fork).isEqualTo(new Checkpoint(8, 80, hashOf(mainHash("8", ""))));
        processor.process(fork, 15);
        Map<String, List<Map<String, Object>>> after = sideTables();

        reset();
        processor.process(GENESIS, 15);
        assertThat(sideTables()).isEqualTo(after);
    }

    /** The checkpoint is the main row of 10 when yaci drops block 10 and below 9 re-syncs on a fork. */
    @Test
    void aCheckpointAtTheMainRowIsGoneWhenYaciRollsBackBelowIt() {
        jdbc.update("delete from block where hash = " + ebbHash(""));
        Checkpoint cp = processor.process(GENESIS, EBB);
        yaciRollsBackAbove(8);
        chain(9, 12, "f");

        Checkpoint fork = new RollbackHandler(yaciDs, properties).check(cp).orElseThrow();

        assertThat(fork).isEqualTo(new Checkpoint(8, 80, hashOf(mainHash("8", ""))));
    }

    @Test
    void aRollbackAcrossTheNumberForksBelowIt() {
        Checkpoint cp = processor.process(GENESIS, 20);
        yaciRollsBackAbove(8);
        chain(9, 15, "f");

        Checkpoint fork = new RollbackHandler(yaciDs, properties).check(cp).orElseThrow();

        assertThat(fork).isEqualTo(new Checkpoint(8, 80, hashOf(mainHash("8", ""))));
        assertThat(jdbc.queryForObject("select count(*) from cexplorer.watched_output where block > 8", Integer.class)).isZero();
        processor.process(fork, 15);
        Map<String, List<Map<String, Object>>> after = sideTables();

        reset();
        processor.process(GENESIS, 15);
        assertThat(sideTables()).isEqualTo(after);
    }

    @Test
    void aRollbackToTheNumberForksAtItsEbb() {
        Checkpoint cp = processor.process(GENESIS, 20);
        yaciRollsBackAbove(EBB);
        chain(11, 15, "f");

        Checkpoint fork = new RollbackHandler(yaciDs, properties).check(cp).orElseThrow();

        assertThat(fork).isEqualTo(new Checkpoint(EBB, 101, hashOf(ebbHash(""))));
        Checkpoint end = processor.process(fork, 15);
        assertThat(end.block()).isEqualTo(15);
    }

    @Test
    void theBlockViewListsTheMainBlockOfTheNumberAndNotTheEbb() {
        // the genesis EBB, as yaci stores it: number 0, Byron, no transactions
        jdbc.update("insert into block (hash, number, slot, epoch, epoch_slot, prev_hash, no_of_txs, era) "
                + "values (rpad('9e', 64, 'e'), 0, 0, 0, 0, null, 0, 1)");
        assertThat(jdbc.queryForList("select id, block_no, slot_no, epoch_no, tx_count from cexplorer.block "
                + "where slot_no in (100, 101)")).containsExactly(
                Map.of("id", 10L, "block_no", 10, "slot_no", 100L, "epoch_no", 0, "tx_count", 1L));
        assertThat(jdbc.queryForObject("select count(*) from cexplorer.block where block_no = 10", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from cexplorer.block where hash = decode(" + ebbHash("") + ", 'hex')",
                Integer.class)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from cexplorer.block", Integer.class)).isEqualTo(20);
        assertThat(jdbc.queryForObject("select count(*) from cexplorer.tx join cexplorer.block on block.id = tx.block_id",
                Integer.class)).isEqualTo(20);
        // the latest block, as the consumer asks for it
        assertThat(jdbc.queryForObject("select block_no from cexplorer.block where block_no is not null "
                + "order by block_no desc limit 1", Integer.class)).isEqualTo(20);
    }

    /** yaci drops every block above {@code n} (both rows of a duplicated number) and their rows. */
    private void yaciRollsBackAbove(long n) {
        jdbc.update("delete from tx_input where spent_at_block > ?", n);
        jdbc.update("delete from address_utxo where block > ?", n);
        jdbc.update("delete from transaction where block > ?", n);
        jdbc.update("delete from block where number > ?", n);
    }

    private void reset() {
        for (String t : List.of("multi_asset", "watched_asset_output", "watched_output", "watched_tx_in", "datum",
                "recent_block", "epoch_nonce")) {
            jdbc.update("delete from cexplorer." + t);
        }
        jdbc.update("delete from store_state");
    }

    private Map<String, List<Map<String, Object>>> sideTables() {
        Map<String, List<Map<String, Object>>> tables = new LinkedHashMap<>();
        tables.put("watched_output", jdbc.queryForList("select * from cexplorer.watched_output order by tx_out_id"));
        tables.put("watched_tx_in", jdbc.queryForList("select * from cexplorer.watched_tx_in order by tx_out_id, tx_out_index"));
        tables.put("recent_block", jdbc.queryForList("select block, hash from cexplorer.recent_block order by block"));
        tables.put("checkpoint", jdbc.queryForList("select block, slot, block_hash from store_state"));
        return tables;
    }
}
