package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker;

import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.DbSyncCompatProperties;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.YaciSparseColumns;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.nonce.PreviewNonceFixture;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.ops.LagProbe;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema.IndexBuilder;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema.SchemaInstaller;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema.YaciPreconditions;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every statement the worker runs reads a bounded number of yaci's rows, wherever the batch is against the tip.
 *
 * <p>The worker's statements are captured as PostgreSQL ran them: auto_explain (ANALYZE, BUFFERS, VERBOSE) logs each
 * one's plan, with {@code plan_cache_mode = force_generic_plan} (the worker's statements are prepared with parameters)
 * and {@code enable_seqscan} off (the seed is small, yaci's real tables are not). The chain is preview's first 40,000
 * blocks (epochs 0-8; epochs 0-1 marked Byron, with an epoch boundary block opening epoch 1) with two transactions
 * each, then empty blocks up to block 500,000, statistics analyzed. Batches run near genesis while the tip is
 * hundreds of thousands of blocks away, across the epoch boundary block, and at a late epoch boundary.
 *
 * <p>A plan that walks one index and filters on another column (e.g. min/max(slot) over a number range answered by
 * walking the slot index from the tip) discards the rows it walks: rows removed by a filter are bounded here, as are
 * the rows each scan of a yaci table returns, and no yaci table may be read by a sequential scan.
 */
@Testcontainers(disabledWithoutDocker = true)
class WorkerQueryPlansPostgresIT {

    private static final String YACI_SCHEMA = "yaci_store";
    private static final String P = "ab".repeat(28);
    private static final String Q = "cd".repeat(28);
    /** A busy watched address: an output in every transaction. */
    private static final String BUSY = "addr_busy";
    private static final String OTHER = "addr7";

    /** Rows a statement may discard through filters, in all its nodes and loops. */
    private static final long WASTE_BOUND = 1_000;
    /** Rows one scan of a yaci table may return: one epoch's blocks (about 4,500 here) is the largest legitimate read. */
    private static final long SCAN_BOUND = 10_000;

    /**
     * Statements that by design pass over a whole side table once (the watch-list purge decides every watched output
     * and spend): their reads grow with the side table, not with the distance to the tip. Their filters are still
     * bounded.
     */
    private static final List<String> WHOLE_SIDE_TABLE = List.of("DELETE FROM cexplorer.watched_output o WHERE NOT EXISTS",
            "DELETE FROM cexplorer.watched_tx_in i WHERE NOT EXISTS");

    /** Fragments of statements each worker path runs, the rewritten ones first. */
    private static final List<String> EXPECTED_STATEMENTS = List.of(
            "SELECT (SELECT slot FROM block WHERE number BETWEEN $1 AND $2 ORDER BY number, slot LIMIT 1) AS lo",
            "WITH RECURSIVE e (epoch, era) AS (",
            "WITH e AS MATERIALIZED (SELECT number, slot, era FROM block",
            "EXISTS (SELECT 1 FROM cexplorer.watched_output o WHERE o.data_hash = d.hash AND o.block <= $",
            "SELECT DISTINCT ON (number) number, hash FROM block WHERE number BETWEEN",
            "SELECT hash, slot, epoch, era FROM block WHERE number = $1 ORDER BY slot DESC LIMIT 1",
            "SELECT EXISTS (SELECT 1 FROM block WHERE number = $1 AND hash = $2)",
            // preconditions
            "SELECT 1 FROM transaction WHERE",
            // batch
            "INSERT INTO cexplorer.multi_asset", "INSERT INTO cexplorer.watched_output", "FROM tx_input ti",
            "INSERT INTO cexplorer.datum",
            // rollback
            "FROM cexplorer.recent_block r JOIN block b", "DELETE FROM cexplorer.watched_output WHERE block >",
            // watch list: backfill and purge
            "ON CONFLICT DO NOTHING", "DELETE FROM cexplorer.watched_output o WHERE NOT EXISTS",
            // nonces
            "INSERT INTO cexplorer.epoch_nonce", "coalesce(vrf_result ->> 'output'",
            // lag
            "FROM cursor_");

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern LOG_LINE = Pattern.compile("^\\d{4}-\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d");

    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16");

    @Test
    void everyWorkerStatementReadsBoundedRows() throws Exception {
        JdbcTemplate admin = new JdbcTemplate(new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword()));
        admin.execute("create schema " + YACI_SCHEMA);
        String sep = PG.getJdbcUrl().contains("?") ? "&" : "?";
        DriverManagerDataSource yaciDs = new DriverManagerDataSource(PG.getJdbcUrl() + sep + "currentSchema=" + YACI_SCHEMA,
                PG.getUsername(), PG.getPassword());
        try (Connection c = yaciDs.getConnection()) {
            ScriptUtils.executeSqlScript(c, new ClassPathResource("yaci-tables.sql"));
        }
        DbSyncCompatProperties props = props(List.of(BUSY), List.of(P));
        new SchemaInstaller(yaciDs, props).install();
        JdbcTemplate jdbc = new JdbcTemplate(yaciDs);
        seed(jdbc);
        assertThat(new IndexBuilder(yaciDs).buildMissing()).isTrue();
        long lastOfEpoch0 = jdbc.queryForObject("select max(number) from block where epoch = 0", Long.class);
        long lastOfEpoch7 = jdbc.queryForObject("select max(number) from block where epoch = 7", Long.class);
        // the busy address's outputs as earlier batches would have left them, outside the ranges the test processes:
        // a statement that reads every watched output up to the batch reads tens of thousands of rows
        jdbc.update("insert into cexplorer.watched_output (tx_out_id, tx_id, tx_hash, output_index, block, slot, data_hash) "
                + "select (t.block << 36) | (t.tx_index::bigint << 24) | (au.output_index::bigint << 12), "
                + "(t.block << 36) | (t.tx_index::bigint << 24), au.tx_hash, au.output_index, au.block, au.slot, au.data_hash "
                + "from address_utxo au join transaction t on t.tx_hash = au.tx_hash "
                + "where (au.block between 1000 and ? or au.block between ? and ?)",
                lastOfEpoch0 - 100, lastOfEpoch0 + 100, lastOfEpoch7 - 100);
        jdbc.execute("analyze");

        String db = PG.getDatabaseName();
        for (String setting : List.of("session_preload_libraries = 'auto_explain'", "auto_explain.log_min_duration = 0",
                "auto_explain.log_analyze = on", "auto_explain.log_buffers = on", "auto_explain.log_verbose = on",
                "auto_explain.log_format = 'json'", "plan_cache_mode = 'force_generic_plan'", "enable_seqscan = off",
                "max_parallel_workers_per_gather = 0")) {
            admin.execute("alter database " + db + " set " + setting);
        }
        int logStart = PG.getLogs().length();

        runWorker(yaciDs, jdbc, props, lastOfEpoch0, lastOfEpoch7);

        Set<String> captured = new HashSet<>();
        Map<String, Execution> worst = worstPerStatement(PG.getLogs().substring(logStart), captured);
        StringBuilder report = new StringBuilder();
        Map<String, String> violations = new LinkedHashMap<>();
        worst.forEach((sql, e) -> {
            report.append("WORKERPLAN waste=").append(e.waste).append(" maxScan=").append(e.maxScan).append(" | ")
                    .append(abbreviate(sql)).append("\n    ").append(String.join(" | ", e.scans)).append("\n");
            boolean wholeSideTable = WHOLE_SIDE_TABLE.stream().anyMatch(sql::startsWith);
            if (e.waste > WASTE_BOUND || (e.maxScan > SCAN_BOUND && !wholeSideTable) || e.seqScan) {
                violations.put(abbreviate(sql), "waste=" + e.waste + " maxScan=" + e.maxScan + " seqScan=" + e.seqScan
                        + " " + String.join(" | ", e.scans));
            }
        });
        System.out.println(report);
        assertThat(worst).as("captured worker statements").hasSizeGreaterThan(20);
        // every rewritten statement, and a statement of every worker path, ran and was measured
        for (String expected : EXPECTED_STATEMENTS) {
            assertThat(captured).as("a captured statement containing: " + expected)
                    .anyMatch(sql -> sql.replaceAll("\\s+", " ").contains(expected));
        }
        assertThat(violations).as("worker statements that read unbounded rows").isEmpty();
    }

    /** One pass over every worker path: preconditions, batches, rollback, watch-list backfill and purge, nonces, lag. */
    private static void runWorker(DriverManagerDataSource yaciDs, JdbcTemplate jdbc, DbSyncCompatProperties props,
                                  long lastOfEpoch0, long lastOfEpoch7) {
        new YaciPreconditions(yaciDs).require();
        new WatchListSync(yaciDs, props).sync();
        RangeProcessor processor = new RangeProcessor(yaciDs, props,
                RangeProcessorPostgresIT.nonceWriter(yaciDs, props));
        CheckpointStore store = new CheckpointStore(yaciDs, props.getSchema());
        Checkpoint cp = processor.process(new Checkpoint(0, 0, null), 100);
        cp = processor.process(cp, 200);

        // rollback: the checkpoint's hash is no longer yaci's
        new RollbackHandler(yaciDs, props).check(new Checkpoint(cp.block(), cp.slot(), "ff".repeat(32)));
        cp = processor.process(store.load(), 200);

        // watch list: an address and a policy added (backfill from block 1), then removed (purge)
        new WatchListSync(yaciDs, props(List.of(BUSY, OTHER), List.of(P, Q))).sync();
        new WatchListSync(yaciDs, props).sync();

        // a Byron boundary with its epoch boundary block (epochs 0-1 are Byron here), then a late one: every nonce
        // from the first Shelley epoch (2) to 8
        cp = processor.process(moveCheckpoint(jdbc, lastOfEpoch0 - 50), lastOfEpoch0 + 50);
        processor.process(moveCheckpoint(jdbc, lastOfEpoch7 - 50), lastOfEpoch7 + 50);

        CursorReader cursor = new CursorReader(yaciDs, 1L);
        cursor.highestBlock();
        new LagProbe(cursor, store).read();
    }

    /** Stores the checkpoint at block {@code n}, as a worker that processed blocks 1..n would have left it. */
    private static Checkpoint moveCheckpoint(JdbcTemplate jdbc, long n) {
        Map<String, Object> b = jdbc.queryForMap("select slot, hash from block where number = ?", n);
        Checkpoint cp = new Checkpoint(n, ((Number) b.get("slot")).longValue(), (String) b.get("hash"));
        jdbc.update("update store_state set block = ?, slot = ?, block_hash = ? where state_id = ?",
                cp.block(), cp.slot(), cp.blockHash(), CheckpointStore.STATE_ID);
        return cp;
    }

    private static DbSyncCompatProperties props(List<String> addresses, List<String> policies) {
        DbSyncCompatProperties p = new DbSyncCompatProperties();
        p.setWatchAddresses(addresses);
        p.setWatchPolicies(policies);
        p.setWorkerBatchBlocks(100);
        return p;
    }

    private static void seed(JdbcTemplate jdbc) {
        List<Object[]> blocks = new ArrayList<>();
        for (PreviewNonceFixture.Row r : PreviewNonceFixture.rows()) {
            blocks.add(new Object[]{String.format("%064x", r.number()), r.number(), r.epoch(), r.slot(), r.epochSlot(),
                    r.epoch() <= 1 ? 1 : r.era(), r.prevHash(),
                    r.nonceVrf() == null ? null : "{\"output\":\"" + r.nonceVrf() + "\"}",
                    r.vrfResult() == null ? null : "{\"output\":\"" + r.vrfResult() + "\"}"});
        }
        jdbc.batchUpdate("insert into block (hash, number, epoch, slot, epoch_slot, era, prev_hash, nonce_vrf, vrf_result, "
                + "no_of_txs) values (?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, 2)", blocks);
        // a Byron epoch boundary block, as yaci stores them on mainnet: the number of epoch 0's last block, one slot
        // later, in epoch 1, no transactions
        jdbc.execute("insert into block (hash, number, epoch, slot, era, prev_hash, no_of_txs) "
                + "select rpad('ebb', 64, 'e'), number, 1, slot + 1, 1, hash, 0 from block "
                + "where epoch = 0 order by number desc limit 1");
        // the chain beyond: half a million blocks in all, so the tip is far from every batch and the planner's
        // generic estimates for a range of block numbers are those of a real chain (0.5% of the rows is thousands)
        jdbc.execute("insert into block (hash, number, epoch, slot, epoch_slot, era, no_of_txs) "
                + "select lpad(to_hex(n), 64, '0'), n, 9 + (n - 40000) / 4320, 777600 + (n - 40000) * 20, "
                + "((n - 40000) * 20) % 86400, 6, 0 from generate_series((select max(number) + 1 from block), 500000) n");
        jdbc.execute("insert into transaction (tx_hash, block, tx_index, slot, epoch, block_hash, invalid) "
                + "select md5('t' || b.number || '/' || i) || md5('u' || b.number || '/' || i), b.number, i, b.slot, b.epoch, "
                + "b.hash, false from block b, generate_series(0, 1) i where b.number >= 1 and b.no_of_txs = 2");
        // output 0 at the busy watched address; output 1 elsewhere, holding a P or Q unit in every 10th block, with a datum
        jdbc.execute("insert into address_utxo (tx_hash, output_index, block, tx_index, slot, epoch, owner_addr, "
                + "lovelace_amount, amounts, data_hash) "
                + "select t.tx_hash, o, t.block, t.tx_index, t.slot, t.epoch, "
                + "case when o = 0 then '" + BUSY + "' else 'addr' || (t.block % 1000) end, 1000000, "
                + "case when o = 1 and t.block % 10 = 0 then jsonb_build_array(jsonb_build_object('unit', 'lovelace', "
                + "  'quantity', 1000000), jsonb_build_object('unit', (case when t.tx_index = 0 then '" + P + "' else '" + Q
                + "' end) || lpad(to_hex(t.block), 8, '0'), 'quantity', 1)) "
                + "else '[{\"unit\":\"lovelace\",\"quantity\":1000000}]'::jsonb end, "
                + "case when o = 1 then md5(t.tx_hash) || md5(t.tx_hash) end "
                + "from transaction t, generate_series(0, 1) o");
        jdbc.execute("insert into assets (id, slot, tx_hash, policy, asset_name, unit, fingerprint, quantity, mint_type, block) "
                + "select gen_random_uuid(), t.slot, t.tx_hash, p.policy, lpad(to_hex(t.block), 8, '0'), p.policy || lpad(to_hex(t.block), 8, '0'), "
                + "'asset' || t.block || p.policy, 1, 'MINT', t.block "
                + "from transaction t join (values (0, '" + P + "'), (1, '" + Q + "')) p(i, policy) on p.i = t.tx_index "
                + "where t.block % 10 = 0");
        // every output is spent in the next block by the transaction of the same index
        jdbc.execute("insert into tx_input (tx_hash, output_index, spent_at_slot, spent_at_block, spent_at_block_hash, "
                + "spent_tx_hash) "
                + "select t.tx_hash, o, t2.slot, t2.block, t2.block_hash, t2.tx_hash "
                + "from transaction t join transaction t2 on t2.block = t.block + 1 and t2.tx_index = t.tx_index, "
                + "generate_series(0, 1) o");
        jdbc.execute("insert into datum (hash, datum, created_at_tx, slot) "
                + "select md5(tx_hash) || md5(tx_hash), 'd87980', tx_hash, slot from transaction");
        jdbc.execute("insert into epoch_param (epoch, params) select e, '{}'::jsonb from generate_series(0, 9) e");
        jdbc.execute("insert into cursor_ (id, block_hash, slot, block_number) "
                + "select 1, hash, slot, number from block order by number desc limit 5");
        YaciSparseColumns.nullOut(jdbc);
        // yaci's create-index.sql indexes, as the README requires
        jdbc.execute("create index idx_transaction_block on transaction(block)");
        jdbc.execute("create index idx_address_utxo_owner_addr on address_utxo(owner_addr)");
        jdbc.execute("create index idx_txn_metadata_tx_hash on transaction_metadata(tx_hash)");
    }

    /** One logged execution, summarized. */
    private record Execution(long waste, long maxScan, boolean seqScan, List<String> scans) {
    }

    /**
     * Per statement text that reads a yaci table, the maximum of each measure over its executions (the scans listed
     * are those of the execution that read the most). Every statement text logged goes into {@code captured}.
     */
    private static Map<String, Execution> worstPerStatement(String log, Set<String> captured) throws Exception {
        Map<String, Execution> worst = new LinkedHashMap<>();
        for (String json : plans(log)) {
            JsonNode root = JSON.readTree(json);
            String sql = root.path("Query Text").asText();
            captured.add(sql);
            JsonNode plan = root.path("Plan");
            List<String> scans = new ArrayList<>();
            long[] acc = new long[2];
            boolean[] seq = new boolean[1];
            boolean yaci = walk(plan, scans, acc, seq);
            if (!yaci) {
                continue; // driver catalog lookups and side-table-only statements
            }
            Execution e = new Execution(acc[0], acc[1], seq[0], scans);
            worst.merge(sql, e, (a, b) -> new Execution(Math.max(a.waste, b.waste), Math.max(a.maxScan, b.maxScan),
                    a.seqScan || b.seqScan, b.waste + b.maxScan > a.waste + a.maxScan ? b.scans : a.scans));
        }
        return worst;
    }

    /** @return whether the plan reads a yaci table */
    private static boolean walk(JsonNode node, List<String> scans, long[] acc, boolean[] seq) {
        long loops = Math.max(1, node.path("Actual Loops").asLong());
        acc[0] += (node.path("Rows Removed by Filter").asLong() + node.path("Rows Removed by Index Recheck").asLong()
                + node.path("Rows Removed by Join Filter").asLong()) * loops;
        boolean yaci = false;
        if (YACI_SCHEMA.equals(node.path("Schema").asText())) {
            yaci = true;
            long rows = node.path("Actual Rows").asLong() * loops;
            acc[1] = Math.max(acc[1], rows);
            String type = node.path("Node Type").asText();
            seq[0] |= type.equals("Seq Scan");
            scans.add(type + " " + node.path("Relation Name").asText()
                    + (node.has("Index Name") ? " using " + node.path("Index Name").asText() : "")
                    + " rows=" + rows
                    + (node.has("Rows Removed by Filter") ? " removed=" + node.path("Rows Removed by Filter").asLong() * loops : ""));
        }
        for (JsonNode child : node.path("Plans")) {
            yaci |= walk(child, scans, acc, seq);
        }
        return yaci;
    }

    /** The JSON plans auto_explain wrote: each "duration: ... plan:" entry and its tab-indented continuation lines. */
    private static List<String> plans(String log) {
        List<String> plans = new ArrayList<>();
        StringBuilder current = null;
        for (String line : log.split("\n")) {
            if (LOG_LINE.matcher(line).find()) {
                if (current != null) {
                    plans.add(current.toString());
                    current = null;
                }
                if (line.contains("LOG:  duration:") && line.contains("plan:")) {
                    current = new StringBuilder();
                }
            } else if (current != null) {
                current.append(line.startsWith("\t") ? line.substring(1) : line).append('\n');
            }
        }
        if (current != null) {
            plans.add(current.toString());
        }
        return plans;
    }

    private static String abbreviate(String sql) {
        String s = sql.replaceAll("\\s+", " ").trim();
        return s.length() > 160 ? s.substring(0, 160) + "..." : s;
    }
}
