package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema;

import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.DbSyncCompatProperties;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.YaciSparseColumns;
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
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every query the views serve ({@code consumer-queries.sql}) has a plan that reaches yaci's big tables (address_utxo,
 * transaction, transaction_metadata, datum) only through an index condition, with yaci's sparse columns NULL.
 *
 * <p>The consumer uses prepared statements, so each query is planned as a generic plan ({@code plan_cache_mode =
 * force_generic_plan}, PREPARE, EXPLAIN EXECUTE). {@code enable_seqscan} is off: a seed small enough for a test makes
 * a sequential scan of a small table the cheaper plan, while on a real chain these tables hold hundreds of millions of
 * rows; with it off, a Seq Scan (or an index scan without an index condition, which reads the whole index) left in the
 * plan means no index path exists at all.
 */
@Testcontainers(disabledWithoutDocker = true)
class ConsumerQueryPlansPostgresIT {

    private static final String YACI_SCHEMA = "yaci_store";
    private static final Set<String> YACI_BIG_TABLES = Set.of("address_utxo", "transaction", "transaction_metadata", "datum");
    private static final Pattern QUERY = Pattern.compile("^-- @query (\\S+)\\n(.*?)(?=^-- @query |\\z)",
            Pattern.MULTILINE | Pattern.DOTALL);
    private static final Pattern PARAM = Pattern.compile("\\$(\\d+)");
    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * Lookups of tx_out by its id ({@code tx_out.id = x}). The id combines the transaction's position (transaction)
     * with the output index (address_utxo), and the planner cannot split an equality on an expression over two tables
     * into an index condition on each; without a single-table per-output key (address_utxo.tx_index, or a side table)
     * no index path exists. None of these is a consumer query: they are the parity check's id-meaning lookups.
     */
    private static final Set<String> NO_INDEX_PATH = Set.of("mean_tx_out", "mean_tx_out_block", "mean_ma_tx_out");

    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16");

    private static DriverManagerDataSource yaciDs;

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

        // 4000 blocks of 8 transactions with 3 outputs each; output 0 of each tx is spent in the next block
        jdbc.execute("insert into block (hash, number, slot, epoch, epoch_slot, block_time, no_of_txs, era) "
                + "select lpad(to_hex(n), 64, '0'), n, n * 20, n / 500, (n * 20) % 10000, 1000 + n * 20, 8, 6 "
                + "from generate_series(1, 4000) n");
        jdbc.execute("insert into transaction (tx_hash, block, tx_index, slot, block_hash, invalid) "
                + "select md5('t' || b || '/' || i) || md5('u' || b || '/' || i), b, i, b * 20, lpad(to_hex(b), 64, '0'), false "
                + "from generate_series(1, 4000) b, generate_series(0, 7) i");
        jdbc.execute("insert into transaction (tx_hash, block, tx_index, slot) "
                + "select md5('g' || g) || md5('h' || g), -1, null, 0 from generate_series(1, 50) g");
        jdbc.execute("insert into address_utxo (tx_hash, output_index, block, tx_index, slot, owner_addr, lovelace_amount, "
                + "amounts, data_hash, inline_datum) "
                + "select t.tx_hash, o, t.block, t.tx_index, t.slot, 'addr' || ((t.block * 8 + t.tx_index + o) % 400), 1000000, "
                + "'[{\"unit\":\"lovelace\",\"quantity\":1000000}]', "
                + "case when o = 2 then md5(t.tx_hash) || md5(t.tx_hash) end, case when o = 1 then 'd87980' end "
                + "from transaction t, generate_series(0, 2) o");
        jdbc.execute("insert into tx_input (tx_hash, output_index, spent_at_slot, spent_at_block, spent_at_block_hash, spent_tx_hash) "
                + "select t.tx_hash, 0, t2.slot, t2.block, t2.block_hash, t2.tx_hash "
                + "from transaction t join transaction t2 on t2.block = t.block + 1 and t2.tx_index = t.tx_index");
        jdbc.execute("insert into transaction_metadata (id, slot, tx_hash, label, body, block, tx_index) "
                + "select gen_random_uuid(), slot, tx_hash, (674 + tx_index % 3)::text, '{\"a\":1}', block, tx_index "
                + "from transaction where block > 0 and tx_index < 3");
        jdbc.execute("insert into datum (hash, datum, created_at_tx, slot) "
                + "select md5(tx_hash) || md5(tx_hash), 'd87980', tx_hash, slot from transaction where block > 0");
        jdbc.execute("insert into epoch_param (epoch, params) select e, '{\"max_tx_size\":16384}' from generate_series(0, 8) e");
        YaciSparseColumns.nullOut(jdbc);

        // side rows: two watched policies; their units sit at output 1 of every tx 3 and 5, spent in the next block
        jdbc.execute("insert into cexplorer.multi_asset (id, policy, name, fingerprint, first_block, first_slot) values "
                + "(1, decode(repeat('aa', 28), 'hex'), '', 'asset1a', 1, 20), (2, decode(repeat('bb', 28), 'hex'), '', 'asset1b', 1, 20)");
        jdbc.execute("insert into cexplorer.watched_asset_output (tx_hash, output_index, position, ident, quantity, tx_out_id, id, block, slot) "
                + "select t.tx_hash, 1, 1, case when t.tx_index = 3 then 1 else 2 end, 1, "
                + "(t.block << 36) | (t.tx_index::bigint << 24) | (1::bigint << 12), "
                + "(t.block << 36) | (t.tx_index::bigint << 24) | (1::bigint << 12) | 1, t.block, t.slot "
                + "from transaction t where t.block > 0 and t.tx_index in (3, 5)");
        jdbc.execute("insert into cexplorer.watched_tx_in (tx_in_id, tx_out_id, tx_out_index, block, slot) "
                + "select (t2.block << 36) | (t2.tx_index::bigint << 24), (t.block << 36) | (t.tx_index::bigint << 24), 1, t2.block, t2.slot "
                + "from transaction t join transaction t2 on t2.block = t.block + 1 and t2.tx_index = 0 "
                + "where t.block > 0 and t.tx_index in (3, 5)");
        jdbc.execute("insert into cexplorer.datum (hash, value, bytes) "
                + "select decode(md5(tx_hash) || md5(tx_hash), 'hex'), '{\"constructor\":0,\"fields\":[]}', decode('d87980', 'hex') "
                + "from transaction where block > 0 and tx_index in (3, 5)");
        jdbc.execute("insert into cexplorer.epoch_nonce (epoch, nonce) select e, decode('00', 'hex') from generate_series(0, 8) e");

        assertThat(new IndexBuilder(yaciDs).buildMissing()).isTrue();
        jdbc.execute("analyze");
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

        assertThat(violations.keySet()).as("queries with a scan of yaci's big tables without an index condition: %s", violations)
                .isEqualTo(new TreeSet<>(NO_INDEX_PATH));
    }

    /** The generic plan of {@code sql} as the consumer prepares it, every parameter left unbound (NULL). */
    private static JsonNode plan(JdbcTemplate one, String name, String sql) throws Exception {
        int params = 0;
        Matcher m = PARAM.matcher(sql);
        while (m.find()) {
            params = Math.max(params, Integer.parseInt(m.group(1)));
        }
        one.execute("prepare " + name + " as " + sql);
        String args = params == 0 ? "" : "(" + String.join(", ", Collections.nCopies(params, "null")) + ")";
        String json = one.queryForObject("explain (format json) execute " + name + args, String.class);
        one.execute("deallocate " + name);
        return JSON.readTree(json).get(0).get("Plan");
    }

    /** Scans of yaci's big tables that have no index condition: Seq Scans and full index scans. */
    private static void unindexedScans(JsonNode node, List<String> found) {
        String type = node.path("Node Type").asText();
        String relation = node.path("Relation Name").asText("");
        if (YACI_BIG_TABLES.contains(relation)) {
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
