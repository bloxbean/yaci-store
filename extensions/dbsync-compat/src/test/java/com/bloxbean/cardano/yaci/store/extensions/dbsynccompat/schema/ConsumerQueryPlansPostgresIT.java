package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema;

import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.DbSyncCompatProperties;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.YaciSparseColumns;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.model.Ids;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every query the views serve ({@code consumer-queries.sql}) has a plan that reaches yaci's big tables (address_utxo,
 * transaction, transaction_metadata, datum, tx_input, block) only through an index condition, with yaci's sparse
 * columns NULL; and every query reads a number of yaci's rows bounded by the watched rows it concerns, never by the
 * chain's length: for a token with no UTxO up to the asked epoch, for one whose latest UTxO is far below the tip, and
 * for one with a thousand UTxOs.
 *
 * <p>The consumer uses prepared statements, so each query is planned as a generic plan ({@code plan_cache_mode =
 * force_generic_plan}, PREPARE, EXPLAIN EXECUTE). {@code enable_seqscan} is off: on a real chain these tables hold
 * hundreds of millions of rows; with it off, a Seq Scan (or an index scan without an index condition, which reads the
 * whole index) left in the plan means no index path exists at all.
 *
 * <p>The chain ({@code consumer-plans-chain.sql}) is shaped like preview's, with the watched rows in its last 20%.
 * Statistics are gathered as autovacuum gathers them on a running yaci: before the cx_* indexes exist, so the
 * indexes' expression statistics come from {@link IndexBuilder} alone.
 */
@Testcontainers(disabledWithoutDocker = true)
class ConsumerQueryPlansPostgresIT {

    private static final String YACI_SCHEMA = "yaci_store";
    private static final Set<String> YACI_BIG_TABLES = Set.of("address_utxo", "transaction", "transaction_metadata", "datum",
            "tx_input", "block");
    private static final Pattern QUERY = Pattern.compile("^-- @query (\\S+)\\n(.*?)(?=^-- @query |\\z)",
            Pattern.MULTILINE | Pattern.DOTALL);
    private static final Pattern PARAM = Pattern.compile("\\$(\\d+)");
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final long TIP = 300_000;
    private static final int TIP_EPOCH = (int) (TIP / 4320);
    /** The watched token whose latest UTxO (output 1 of tx 0) sits in block {@value #OLD_BLOCK}, far below the tip. */
    private static final long OLD_IDENT = 6;
    private static final long OLD_BLOCK = 242_000;
    private static final long OLD_TX_OUT_ID = Ids.txOutId(OLD_BLOCK, 0, 1);
    /** A token with a few UTxOs, the first in block 280,000 (epoch 64). */
    private static final long FEW_IDENT = 3;
    /** A token with 1,001 UTxOs from block 240,000 (epoch 55). */
    private static final long BIG_IDENT = 1;
    /** Rows of yaci's tables a lookup that starts from one watched row may read, whatever the chain's length. */
    private static final long BOUNDED_ROWS = 100;
    /** Wall-clock cap of one execution of any consumer query on this chain. */
    private static final long MAX_MILLIS = 1500;

    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16");

    private static DriverManagerDataSource yaciDs;
    private static long watchedRows;

    @BeforeAll
    static void seed() throws Exception {
        JdbcTemplate admin = new JdbcTemplate(new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword()));
        admin.execute("create schema " + YACI_SCHEMA);
        String sep = PG.getJdbcUrl().contains("?") ? "&" : "?";
        yaciDs = new DriverManagerDataSource(PG.getJdbcUrl() + sep + "currentSchema=" + YACI_SCHEMA,
                PG.getUsername(), PG.getPassword());
        try (Connection c = yaciDs.getConnection()) {
            ScriptUtils.executeSqlScript(c, new ClassPathResource("yaci-tables.sql"));
        }
        new SchemaInstaller(yaciDs, new DbSyncCompatProperties()).install();
        JdbcTemplate jdbc = new JdbcTemplate(yaciDs);
        // yaci's create-index.sql indexes the views rely on
        jdbc.execute("create index idx_transaction_block on transaction(block)");
        jdbc.execute("create index idx_address_utxo_owner_addr on address_utxo(owner_addr)");
        jdbc.execute("create index idx_txn_metadata_tx_hash on transaction_metadata(tx_hash)");
        try (Connection c = yaciDs.getConnection()) {
            ScriptUtils.executeSqlScript(c, new ClassPathResource("consumer-plans-chain.sql"));
        }
        YaciSparseColumns.nullOut(jdbc);
        jdbc.execute("analyze");

        IndexBuilder indexes = new IndexBuilder(yaciDs);
        assertThat(indexes.buildMissing()).isTrue();
        assertThat(indexes.gatherStatistics()).isEqualTo(IndexBuilder.StatisticsState.PRESENT);
        watchedRows = jdbc.queryForObject("select (select count(*) from cexplorer.watched_output) "
                + "+ (select count(*) from cexplorer.watched_asset_output) + (select count(*) from cexplorer.watched_tx_in)",
                Long.class);
    }

    @Test
    void everyConsumerQueryReachesYacisTablesThroughAnIndex() throws Exception {
        Map<String, String> queries = queries();
        assertThat(queries).hasSize(25).containsKeys("low_bounds", "high_bounds", "registrations", "bridge_txs", "mean_tx_out");

        Map<String, List<String>> violations = new TreeMap<>();
        try (Connection c = yaciDs.getConnection()) {
            JdbcTemplate one = new JdbcTemplate(new SingleConnectionDataSource(c, true));
            one.execute("set search_path = cexplorer");
            one.execute("set plan_cache_mode = force_generic_plan");
            one.execute("set enable_seqscan = off");
            one.execute("set max_parallel_workers_per_gather = 0");
            for (Map.Entry<String, String> q : queries.entrySet()) {
                JsonNode plan = plan(one, q.getKey(), q.getValue());
                List<String> found = new ArrayList<>();
                unindexedScans(plan, found);
                if (!found.isEmpty()) {
                    violations.put(q.getKey(), found);
                }
            }
        }

        assertThat(violations).as("queries with a scan of yaci's big tables without an index condition").isEmpty();
    }

    /**
     * A lookup that starts from one watched row (a token's latest UTxO, an id, a block's bounds) reads a bounded number
     * of yaci's rows, measured with EXPLAIN ANALYZE on the generic plan: a plan that walks the chain backward from
     * the tip until it meets the row reads tens of thousands here.
     */
    @Test
    void lookupsFromOneWatchedRowReadBoundedRows() throws Exception {
        Map<String, String> queries = queries();
        Map<String, String> args = new LinkedHashMap<>();
        args.put("token_utxo_for_epoch", OLD_IDENT + ", " + TIP_EPOCH);
        args.put("low_bounds", "250000");
        args.put("high_bounds", "250000");
        args.put("mean_tx_out", String.valueOf(OLD_TX_OUT_ID));
        args.put("mean_tx_out_block", String.valueOf(OLD_TX_OUT_ID));
        args.put("mean_ma_tx_out", String.valueOf(Ids.maTxOutId(OLD_TX_OUT_ID, (int) OLD_IDENT)));

        Map<String, Long> read = new TreeMap<>();
        try (Connection c = yaciDs.getConnection()) {
            JdbcTemplate one = new JdbcTemplate(new SingleConnectionDataSource(c, true));
            one.execute("set search_path = cexplorer");
            one.execute("set plan_cache_mode = force_generic_plan");
            one.execute("set enable_seqscan = off");
            one.execute("set max_parallel_workers_per_gather = 0");
            for (Map.Entry<String, String> a : args.entrySet()) {
                String name = a.getKey();
                one.execute("prepare " + name + " as " + queries.get(name));
                String json = one.queryForObject("explain (analyze, verbose, format json) execute " + name + "("
                        + a.getValue() + ")", String.class);
                if (name.equals("token_utxo_for_epoch")) {
                    // the lookup really reaches the old UTxO
                    assertThat(one.queryForMap("execute " + name + "(" + a.getValue() + ")"))
                            .containsEntry("tx_block_no", (int) OLD_BLOCK).containsEntry("utxo_index", 1);
                }
                one.execute("deallocate " + name);
                read.put(name, rowsRead(JSON.readTree(json).get(0).get("Plan")));
            }
        }
        assertThat(read).allSatisfy((name, rows) -> assertThat(rows).as(name).isPositive().isLessThanOrEqualTo(BOUNDED_ROWS));
    }

    /**
     * Every parameterized consumer query, for a token with no UTxO up to the asked block or epoch, one with a few UTxOs
     * after it, one whose latest UTxO is far below the tip, and one with a thousand UTxOs (asked before and after its
     * first): EXPLAIN ANALYZE on the generic plan reads at most a few rows of yaci's tables per watched row, and one
     * execution takes at most {@value #MAX_MILLIS} ms. A plan that walks the chain from the tip reads hundreds of
     * thousands of rows here.
     */
    @Test
    void everyConsumerQueryReadsRowsBoundedByTheWatchedRows() throws Exception {
        Map<String, String> queries = queries();
        List<String[]> cases = watchedRowCases();
        cases.addAll(chainCases());
        Map<String, String> violations = new TreeMap<>();
        try (Connection c = yaciDs.getConnection()) {
            c.setAutoCommit(false);
            JdbcTemplate one = consumerSession(c);
            runBounded(one, queries, cases, violations, false);
            c.rollback();
        }
        assertThat(violations).as("consumer queries reading rows beyond the watched rows, or slower than "
                + MAX_MILLIS + " ms").isEmpty();
    }

    /**
     * At preview's estimates the generic plan of token_utxo_for_epoch is Limit, Incremental Sort (presorted on
     * block_no), over cx_block_no walked backward from the tip: the LIMIT discounts the walk's cost by the estimated
     * join rows, so the more rows the planner expects for a token, the cheaper the walk looks, whether or not the token
     * has a UTxO up to the asked epoch (on preview: 746 s for 0 rows). Preview's estimate is reproduced here by pinning
     * watched_asset_output.ident's n_distinct to 1 (every watched asset output taken as the token's), in a transaction
     * rolled back at the end.
     *
     * <p>The trap is shown with Postgres's default (enable_incremental_sort on): the walk is there. With the consumer's
     * required setting (enable_incremental_sort off, README "Consumer settings") it is gone, and every query that
     * starts from watched rows reads rows bounded by them within the time cap, as does every query that does not.
     * governance_body_utxo has the same shape, but its join on tx_out.data_hash (a coalesce of address_utxo's hash and a datum subquery) caps its estimate at
     * one row in 200, so no pinned statistic makes it walk here; it is checked bounded with the setting.
     */
    @Test
    void theConsumerSettingKeepsWatchedRowLookupsOffTheChainWalkAtPreviewEstimates() throws Exception {
        Map<String, String> queries = queries();
        Map<String, String> violations = new TreeMap<>();
        try (Connection c = yaciDs.getConnection()) {
            c.setAutoCommit(false);
            JdbcTemplate one = consumerSession(c);
            one.execute("alter table cexplorer.watched_asset_output alter column ident set (n_distinct = 1)");
            one.execute("analyze cexplorer.watched_asset_output");

            // the trap, with Postgres's default. token_utxo_for_epoch only: governance_body_utxo has the same shape,
            // but its join on tx_out.data_hash (coalesce of address_utxo's hash and a datum subquery) caps its join
            // estimate at one row in 200, so no pinned statistic makes the walk look cheap in this fixture
            // (tried: ident, multi_asset.policy, address_utxo.owner_addr down to n_distinct 1, datum.hash, reltuples).
            assertThat(one.queryForObject("show enable_incremental_sort", String.class)).isEqualTo("on");
            for (String args : List.of(BIG_IDENT + ", 54", OLD_IDENT + ", " + TIP_EPOCH, FEW_IDENT + ", 60")) {
                JsonNode plan = plan(one, "token_utxo_for_epoch", queries.get("token_utxo_for_epoch"), args);
                System.out.println("CONSUMERPLAN default token_utxo_for_epoch(" + args + ") | "
                        + String.join(" > ", topNodes(plan, new ArrayList<>(), 0)));
                assertThat(walksTheChain(plan)).as("token_utxo_for_epoch(" + args + ") walks cx_block_no").isTrue();
            }

            one.execute("set enable_incremental_sort = off");
            List<String[]> cases = watchedRowCases();
            cases.addAll(chainCases()); // the setting must not cost the queries that never start from watched rows
            runBounded(one, queries, cases, violations, true);
            c.rollback();
        }
        assertThat(violations).as("with enable_incremental_sort off: queries walking the chain, reading rows beyond the "
                + "watched rows, or slower than " + MAX_MILLIS + " ms").isEmpty();
    }

    /**
     * The README's consumer setting, both forms: per role (ALTER ROLE ... SET, applied at each login of the role) and
     * per connection (the libpq/JDBC options parameter); neither reaches other sessions of the database.
     */
    @Test
    void theConsumerSettingReachesTheConsumersSessionsOnly() {
        JdbcTemplate admin = new JdbcTemplate(new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword()));
        admin.execute("drop role if exists cx_consumer");
        admin.execute("create role cx_consumer login password 'consumer'");
        admin.execute("ALTER ROLE cx_consumer SET enable_incremental_sort = off");
        String sep = PG.getJdbcUrl().contains("?") ? "&" : "?";

        assertThat(new JdbcTemplate(new DriverManagerDataSource(PG.getJdbcUrl(), "cx_consumer", "consumer"))
                .queryForObject("show enable_incremental_sort", String.class)).isEqualTo("off");
        assertThat(new JdbcTemplate(new DriverManagerDataSource(PG.getJdbcUrl() + sep
                + "options=-c%20enable_incremental_sort%3Doff", PG.getUsername(), PG.getPassword()))
                .queryForObject("show enable_incremental_sort", String.class)).isEqualTo("off");
        assertThat(admin.queryForObject("show enable_incremental_sort", String.class)).isEqualTo("on");
    }

    /** A session set up as the consumer's statements run: generic plans; seq scans off (see the class comment). */
    private static JdbcTemplate consumerSession(Connection c) {
        JdbcTemplate one = new JdbcTemplate(new SingleConnectionDataSource(c, true));
        one.execute("set search_path = cexplorer");
        one.execute("set plan_cache_mode = force_generic_plan");
        one.execute("set enable_seqscan = off");
        one.execute("set max_parallel_workers_per_gather = 0");
        one.execute("set statement_timeout = '20s'");
        return one;
    }

    /**
     * Runs each case under EXPLAIN ANALYZE and once more for its wall-clock time, records a violation when it reads more
     * than 4 rows of yaci's tables per watched row, takes over {@value #MAX_MILLIS} ms, fails, or (when
     * {@code noWalk}) walks the chain, and prints each plan's top nodes.
     */
    private static void runBounded(JdbcTemplate one, Map<String, String> queries, List<String[]> cases,
                                   Map<String, String> violations, boolean noWalk) throws Exception {
        long rowBound = 4 * watchedRows;
        StringBuilder report = new StringBuilder();
        for (String[] q : cases) {
            String name = q[0];
            String key = name + " (" + q[1] + ")";
            String args = q[2].isEmpty() ? "" : "(" + q[2] + ")";
            one.execute("prepare q as " + queries.get(name));
            one.execute("savepoint q");
            try {
                String json = one.queryForObject("explain (analyze, verbose, timing off, format json) execute q" + args,
                        String.class);
                JsonNode plan = JSON.readTree(json).get(0).get("Plan");
                long rows = rowsRead(plan);
                long start = System.nanoTime();
                one.queryForList("execute q" + args);
                long millis = (System.nanoTime() - start) / 1_000_000;
                boolean walks = walksTheChain(plan);
                report.append(String.format("CONSUMERPLAN %-42s rows=%-8d %5d ms%s | %s%n", key, rows, millis,
                        walks ? " WALK" : "", String.join(" > ", topNodes(plan, new ArrayList<>(), 0))));
                if (rows > rowBound || millis > MAX_MILLIS || (noWalk && walks)) {
                    violations.put(key, "rows=" + rows + " (bound " + rowBound + ") ms=" + millis + (walks ? " walks" : ""));
                }
                one.execute("release savepoint q");
            } catch (RuntimeException e) {
                one.execute("rollback to savepoint q");
                report.append("CONSUMERPLAN ").append(key).append(" failed: ").append(e.getMessage()).append('\n');
                violations.put(key, String.valueOf(e.getMessage()));
            } finally {
                one.execute("deallocate q");
            }
        }
        System.out.println(report);
    }

    /** An Incremental Sort over cx_block_no: the walk of the chain backward from the tip until the LIMIT is met. */
    private static boolean walksTheChain(JsonNode node) {
        if ("Incremental Sort".equals(node.path("Node Type").asText()) && uses(node, "cx_block_no")) {
            return true;
        }
        for (JsonNode child : node.path("Plans")) {
            if (walksTheChain(child)) {
                return true;
            }
        }
        return false;
    }

    private static boolean uses(JsonNode node, String index) {
        if (index.equals(node.path("Index Name").asText())) {
            return true;
        }
        for (JsonNode child : node.path("Plans")) {
            if (uses(child, index)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The queries that do not start from watched rows (the tip, blocks by number or slot, epoch parameters, a block by
     * a transaction hash, the id bounds of a block): {name, "-", arguments}.
     */
    private static List<String[]> chainCases() {
        List<String[]> cases = new ArrayList<>();
        cases.add(new String[]{"latest_block", "-", ""});
        cases.add(new String[]{"blocks_by_numbers", "-", "290000, 290010"});
        cases.add(new String[]{"highest_block", "-", "290100, 5795000, 5805000, "
                + "to_timestamp(5801000) at time zone 'UTC' - interval '2 hours', "
                + "to_timestamp(5801000) at time zone 'UTC' + interval '2 hours'"});
        cases.add(new String[]{"latest_stable_epoch", "-", "2160"});
        cases.add(new String[]{"max_tx_size", "-", "250000"});
        cases.add(new String[]{"block_info_for_tx_hash", "-", "decode(md5('t250001/0') || md5('u250001/0'), 'hex')"});
        cases.add(new String[]{"low_bounds", "-", "250000"});
        cases.add(new String[]{"high_bounds", "-", "250000"});
        return cases;
    }

    /**
     * The queries that start from watched rows (token_utxo_for_epoch, governance_body_utxo, registrations,
     * deregistrations, asset_creates, asset_spends, bridge_txs), each for a token with no UTxO up to the asked block or
     * epoch, one with a few UTxOs after it, one whose latest UTxO is far below the tip, and one with a thousand UTxOs
     * asked before and after its first: {name, case label, arguments}.
     */
    private static List<String[]> watchedRowCases() {
        List<String[]> cases = new ArrayList<>();
        // label, ident, epoch, block number, window from, window to
        for (Object[] c : new Object[][]{
                {"before first", FEW_IDENT, 60, 270_000L, 250_000L, 270_000L},
                {"after first", FEW_IDENT, TIP_EPOCH, TIP, 270_000L, TIP},
                {"far below tip", OLD_IDENT, TIP_EPOCH, TIP, 0L, TIP},
                {"many", BIG_IDENT, TIP_EPOCH, TIP, 240_000L, TIP},
                {"many before first", BIG_IDENT, 54, 230_000L, 200_000L, 235_000L}}) {
            String label = (String) c[0];
            long ident = (Long) c[1];
            long block = (Long) c[3];
            long from = (Long) c[4];
            long to = (Long) c[5];
            String policy = "decode(repeat('" + String.format("%02x", ident) + "', 28), 'hex')";
            String lo = String.valueOf(from << 36);
            String hi = String.valueOf(((to + 1) << 36) - 1);
            String ids2 = lo + ", " + hi + ", " + lo + ", " + hi;
            String ids3 = ids2 + ", " + lo + ", " + hi;
            cases.add(new String[]{"token_utxo_for_epoch", label, ident + ", " + c[2]});
            cases.add(new String[]{"governance_body_utxo", label, "'addrtok', " + policy + ", " + block});
            cases.add(new String[]{"registrations", label,
                    "'addrtok', " + ident + ", " + from + ", 0, " + to + ", 0, 100, 0, " + ids3});
            cases.add(new String[]{"deregistrations", label, "'addrtok', " + from + ", 0, " + to + ", 0, 100, 0, " + ids2});
            cases.add(new String[]{"asset_creates", label, ident + ", " + from + ", 0, " + to + ", 0, 100, 0, " + ids3});
            cases.add(new String[]{"asset_spends", label, ident + ", " + from + ", 0, " + to + ", 0, 100, 0, " + ids2});
            cases.add(new String[]{"bridge_txs", label, "'addrtok', 'addr7', " + policy + ", ''::bytea, 674, " + block});
        }
        return cases;
    }

    /** The plan's first scans, in plan order: the table or index each reads and how often. */
    private static List<String> topNodes(JsonNode node, List<String> out, int depth) {
        String type = node.path("Node Type").asText();
        if (out.size() < 6 && (type.endsWith("Scan") || type.equals("Incremental Sort") || type.equals("Sort"))) {
            String what = node.has("Index Name") ? node.path("Index Name").asText() : node.path("Relation Name").asText("");
            out.add(type + (what.isEmpty() ? "" : " " + what) + " x" + node.path("Actual Loops").asLong());
        }
        for (JsonNode child : node.path("Plans")) {
            topNodes(child, out, depth + 1);
        }
        return out;
    }

    /** Rows the plan's scans of yaci's big tables returned or discarded, over all their loops. */
    private static long rowsRead(JsonNode node) {
        long total = 0;
        if (isYaciBigTable(node)) {
            long loops = Math.max(1, node.path("Actual Loops").asLong());
            total = (node.path("Actual Rows").asLong() + node.path("Rows Removed by Filter").asLong()
                    + node.path("Rows Removed by Index Recheck").asLong()) * loops;
        }
        for (JsonNode child : node.path("Plans")) {
            total += rowsRead(child);
        }
        return total;
    }

    /** The generic plan of {@code sql} as the consumer prepares it, every parameter left unbound (NULL). */
    private static JsonNode plan(JdbcTemplate one, String name, String sql) throws Exception {
        return plan(one, name, sql, null);
    }

    /** The generic plan of {@code sql} executed with {@code args} (every parameter NULL when null), not run. */
    private static JsonNode plan(JdbcTemplate one, String name, String sql, String givenArgs) throws Exception {
        int params = 0;
        Matcher m = PARAM.matcher(sql);
        while (m.find()) {
            params = Math.max(params, Integer.parseInt(m.group(1)));
        }
        one.execute("prepare " + name + " as " + sql);
        String args = givenArgs != null ? "(" + givenArgs + ")"
                : params == 0 ? "" : "(" + String.join(", ", Collections.nCopies(params, "null")) + ")";
        String json = one.queryForObject("explain (verbose, format json) execute " + name + args, String.class);
        one.execute("deallocate " + name);
        return JSON.readTree(json).get(0).get("Plan");
    }

    /** Scans of yaci's big tables that have no index condition: Seq Scans and full index scans. */
    private static void unindexedScans(JsonNode node, List<String> found) {
        String type = node.path("Node Type").asText();
        String relation = node.path("Relation Name").asText("");
        if (isYaciBigTable(node)) {
            boolean indexed = switch (type) {
                case "Index Scan", "Index Only Scan" -> node.has("Index Cond");
                case "Bitmap Heap Scan" -> node.has("Recheck Cond");
                default -> false;
            };
            if (!indexed) {
                found.add(type + " on " + relation + " " + node.path("Alias").asText());
            }
        }
        for (JsonNode child : node.path("Plans")) {
            unindexedScans(child, found);
        }
    }

    /** A scan of one of yaci's big tables (the side tables share some names, e.g. datum: the schema tells them apart). */
    private static boolean isYaciBigTable(JsonNode node) {
        return YACI_SCHEMA.equals(node.path("Schema").asText()) && YACI_BIG_TABLES.contains(node.path("Relation Name").asText());
    }

    private static Map<String, String> queries() throws Exception {
        String text;
        try (var in = new ClassPathResource("consumer-queries.sql").getInputStream()) {
            text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        Map<String, String> queries = new LinkedHashMap<>();
        Matcher m = QUERY.matcher(text);
        while (m.find()) {
            queries.put(m.group(1), m.group(2).strip());
        }
        return queries;
    }
}
