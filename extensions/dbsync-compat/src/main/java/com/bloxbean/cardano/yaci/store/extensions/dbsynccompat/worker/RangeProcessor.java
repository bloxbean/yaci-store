package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.DbSyncCompatProperties;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.datum.DatumJson;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.model.AssetPositions;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.model.Ids;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.nonce.NonceWriter;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema.SchemaInstaller;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Brings the side tables forward over one block range, reading yaci's committed tables with SQL. Everything a range
 * writes, and the checkpoint, is written in one transaction: a failure leaves no side rows and no checkpoint move.
 *
 * <p>yaci's tables are read unqualified, through the connection's current schema; the side tables are in the
 * configured schema. The transaction is REPEATABLE READ, so the block hash saved in the checkpoint and the rows
 * written come from one snapshot of yaci's tables.
 *
 * <p>The checkpoint is written to yaci's {@code store_state} with plain JDBC in the same transaction, not through
 * {@code StoreStateService}: that service is JPA-backed, and plain JDBC on the same connection is atomic with the
 * side rows under any transaction manager. The same transaction records the range's block hashes in
 * {@code recent_block}, where {@link RollbackHandler} finds fork points (see {@link CheckpointStore}).
 *
 * <p>The range is processed only if yaci's block at {@code from} still has {@code from}'s hash, read in the same
 * snapshot: a rollback yaci commits after the last {@link RollbackHandler#check} would otherwise stack new-chain
 * blocks on old-chain side rows under a checkpoint whose hash matches yaci, and go undetected for good.
 *
 * <p>When the range reaches into a new epoch, the same transaction writes that epoch's nonce row (and any before it
 * that is missing) through {@link NonceWriter}.
 */
@Slf4j
public class RangeProcessor {

    public static final String STATE_ID = CheckpointStore.STATE_ID;
    private static final Pattern POLICY_ID = Pattern.compile("^[0-9a-f]{56}$");
    private static final HexFormat HEX = HexFormat.of();

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final CheckpointStore checkpoints;
    private final NonceWriter nonceWriter;
    private final String schema;
    private final String[] addresses;
    private final String[] policies;

    public RangeProcessor(DataSource dataSource, DbSyncCompatProperties properties, NonceWriter nonceWriter) {
        this.nonceWriter = nonceWriter;
        this.jdbc = new JdbcTemplate(dataSource);
        this.transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.schema = SchemaInstaller.requireSafe(properties.getSchema(), "store.dbsync-compat.schema");
        this.checkpoints = new CheckpointStore(jdbc, schema);
        this.addresses = properties.getWatchAddresses().stream().map(String::trim).distinct().toArray(String[]::new);
        this.policies = properties.getWatchPolicies().stream()
                .map(RangeProcessor::policyId)
                .distinct().toArray(String[]::new);
    }

    /**
     * Processes blocks {@code from.block + 1 .. toBlock} and saves the checkpoint at {@code toBlock}.
     *
     * @return the new checkpoint; {@code from} itself when {@code toBlock <= from.block}
     * @throws IllegalArgumentException if {@code toBlock} is beyond yaci's highest block
     * @throws ChainMovedException      if yaci's block at {@code from.block} (above 0) no longer has
     *                                  {@code from.blockHash}; nothing is written
     */
    public Checkpoint process(Checkpoint from, long toBlock) {
        if (toBlock <= from.block()) {
            return from;
        }
        return transaction.execute(status -> processInTransaction(from, toBlock));
    }

    private Checkpoint processInTransaction(Checkpoint from, long toBlock) {
        if (from.block() > 0) {
            String yaciHash = checkpoints.yaciHash(from.block());
            if (yaciHash == null || !yaciHash.equals(from.blockHash())) {
                throw new ChainMovedException(from, yaciHash);
            }
        }
        long fromBlock = from.block() + 1;
        Long maxBlock = jdbc.queryForObject("SELECT max(number) FROM block", Long.class);
        if (maxBlock == null || toBlock > maxBlock) {
            throw new IllegalArgumentException("toBlock " + toBlock + " is beyond yaci's highest block " + maxBlock);
        }
        List<Map<String, Object>> last = jdbc.queryForList("SELECT hash, slot, epoch, era FROM block WHERE number = ?", toBlock);
        if (last.size() != 1) {
            throw new IllegalStateException("expected one yaci block with number " + toBlock + ", found " + last.size());
        }
        // Slot bounds of the range: yaci indexes its tables by slot, not by block number.
        Map<String, Object> slots = jdbc.queryForMap(
                "SELECT min(slot) AS lo, max(slot) AS hi FROM block WHERE number BETWEEN ? AND ?", fromBlock, toBlock);
        Range r = new Range(fromBlock, toBlock, ((Number) slots.get("lo")).longValue(), ((Number) slots.get("hi")).longValue());

        int assets = insertMultiAssets(r);
        int outputs = insertWatchedAssetOutputs(r);
        int spends = insertWatchedTxIns(r);
        int datums = upsertDatums(r);
        int nonces = writeNonces(last.get(0));

        Checkpoint to = new Checkpoint(toBlock, ((Number) last.get(0).get("slot")).longValue(), (String) last.get(0).get("hash"));
        checkpoints.recordRecent(fromBlock, toBlock);
        checkpoints.save(to);
        log.debug("dbsync-compat blocks {}..{}: {} multi_asset, {} watched outputs, {} watched spends, {} datums, {} epoch nonces",
                fromBlock, toBlock, assets, outputs, spends, datums, nonces);
        return to;
    }

    /**
     * Epoch nonce rows of every epoch boundary the range crossed: up to the epoch of {@code toBlock}, whose first block
     * is processed by now. One indexed lookup when the range crossed none. Byron blocks have no nonce.
     */
    private int writeNonces(Map<String, Object> toBlockRow) {
        Number era = (Number) toBlockRow.get("era");
        Number epoch = (Number) toBlockRow.get("epoch");
        if (era == null || era.intValue() < 2 || epoch == null) {
            return 0;
        }
        return nonceWriter.writeBoundary(epoch.intValue() - 1);
    }

    /** Units first minted in the range get the next ids, in (block, tx_index, unit) order, dense from max(id) + 1. */
    private int insertMultiAssets(Range r) {
        // max(id) + row_number rather than the sequence: nextval is not rolled back, so a failed batch would leave
        // gaps and the retry would assign different ids than db-sync.
        return jdbc.update("INSERT INTO " + schema + ".multi_asset (id, policy, name, fingerprint, first_block, first_slot) "
                + "SELECT coalesce((SELECT max(id) FROM " + schema + ".multi_asset), 0) "
                + "         + row_number() OVER (ORDER BY f.block, f.tx_index, f.unit), "
                + "       decode(substr(f.unit, 1, 56), 'hex'), decode(substr(f.unit, 57), 'hex'), f.fingerprint, f.block, f.slot "
                + "FROM (SELECT DISTINCT ON (a.unit) a.unit, a.fingerprint, a.block, a.tx_index, a.slot "
                + "      FROM assets a "
                + "      WHERE a.slot BETWEEN ? AND ? AND a.block BETWEEN ? AND ? AND a.unit <> 'lovelace' "
                + "      ORDER BY a.unit, a.block, a.tx_index) f "
                + "WHERE NOT EXISTS (SELECT 1 FROM " + schema + ".multi_asset m "
                + "                  WHERE m.policy = decode(substr(f.unit, 1, 56), 'hex') "
                + "                    AND m.name = decode(substr(f.unit, 57), 'hex'))",
                r.loSlot, r.hiSlot, r.fromBlock, r.toBlock);
    }

    /** One row per (output, unit under a watched policy) created in the range; collateral returns are skipped. */
    private int insertWatchedAssetOutputs(Range r) {
        if (policies.length == 0) {
            return 0;
        }
        // The CTE is materialized so the policy filter runs before decode(), which would fail on 'lovelace'.
        List<Map<String, Object>> rows = jdbc.queryForList(
                "WITH o AS MATERIALIZED ("
                        + "  SELECT au.tx_hash, au.output_index, au.block, au.tx_index, au.slot, au.amounts::text AS amounts, "
                        + "         e.ord, e.el->>'unit' AS unit, (e.el->>'quantity')::numeric AS quantity "
                        + "  FROM address_utxo au "
                        + "  CROSS JOIN LATERAL jsonb_array_elements(au.amounts) WITH ORDINALITY e(el, ord) "
                        + "  WHERE au.slot BETWEEN ? AND ? AND au.block BETWEEN ? AND ? "
                        + "    AND NOT coalesce(au.is_collateral_return, false) "
                        + "    AND left(e.el->>'unit', 56) = ANY (?)) "
                        + "SELECT o.*, m.id AS ident FROM o "
                        + "LEFT JOIN " + schema + ".multi_asset m "
                        + "  ON m.policy = decode(substr(o.unit, 1, 56), 'hex') AND m.name = decode(substr(o.unit, 57), 'hex') "
                        + "ORDER BY o.block, o.tx_index, o.output_index, o.ord",
                r.loSlot, r.hiSlot, r.fromBlock, r.toBlock, policies);

        List<Object[]> inserts = new ArrayList<>();
        Map<String, Map<String, Integer>> positionsByOutput = new HashMap<>();
        Set<String> seen = new HashSet<>();
        for (Map<String, Object> row : rows) {
            String txHash = (String) row.get("tx_hash");
            int outputIndex = ((Number) row.get("output_index")).intValue();
            String unit = (String) row.get("unit");
            String output = txHash + "#" + outputIndex;
            if (!seen.add(output + "/" + unit)) {
                continue; // a unit repeated in one output: AssetPositions keeps the first, and so does this
            }
            Map<String, Integer> positions = positionsByOutput.computeIfAbsent(output,
                    k -> AssetPositions.of((String) row.get("amounts")));
            Integer position = positions.get(unit);
            Number ident = (Number) row.get("ident");
            if (position == null || ident == null) {
                throw new IllegalStateException("output " + output + " holds " + unit
                        + (ident == null ? " but no multi_asset row exists for it" : " but it has no position"));
            }
            long block = ((Number) row.get("block")).longValue();
            long txOutId = Ids.txOutId(block, ((Number) row.get("tx_index")).intValue(), outputIndex);
            inserts.add(new Object[]{txHash, outputIndex, position, ident.longValue(), (BigDecimal) row.get("quantity"),
                    txOutId, Ids.maTxOutId(txOutId, position), block, row.get("slot")});
        }
        jdbc.batchUpdate("INSERT INTO " + schema + ".watched_asset_output "
                + "(tx_hash, output_index, position, ident, quantity, tx_out_id, id, block, slot) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)", inserts);
        return inserts.size();
    }

    /**
     * Spends in the range of an output at a watched address or holding a watched asset. The spent output may come
     * from any earlier block, so watched assets are looked up in the side table, not in this range.
     */
    private int insertWatchedTxIns(Range r) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT st.block AS in_block, st.tx_index AS in_tx_index, st.slot AS in_slot, "
                        + "       au.block, au.tx_index, au.output_index "
                        + "FROM tx_input ti "
                        + "JOIN address_utxo au ON au.tx_hash = ti.tx_hash AND au.output_index = ti.output_index "
                        + "JOIN transaction st ON st.tx_hash = ti.spent_tx_hash "
                        + "WHERE ti.spent_at_block BETWEEN ? AND ? "
                        + "  AND (au.owner_addr = ANY (?) "
                        + "       OR EXISTS (SELECT 1 FROM " + schema + ".watched_asset_output w "
                        + "                  WHERE w.tx_hash = au.tx_hash AND w.output_index = au.output_index)) "
                        + "ORDER BY st.block, st.tx_index, au.block, au.tx_index, au.output_index",
                r.fromBlock, r.toBlock, addresses);

        List<Object[]> inserts = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            long inBlock = ((Number) row.get("in_block")).longValue();
            inserts.add(new Object[]{
                    Ids.txId(inBlock, ((Number) row.get("in_tx_index")).intValue()),
                    Ids.txId(((Number) row.get("block")).longValue(), ((Number) row.get("tx_index")).intValue()),
                    ((Number) row.get("output_index")).intValue(),
                    inBlock, row.get("in_slot")});
        }
        jdbc.batchUpdate("INSERT INTO " + schema + ".watched_tx_in (tx_in_id, tx_out_id, tx_out_index, block, slot) "
                + "VALUES (?, ?, ?, ?, ?)", inserts);
        return inserts.size();
    }

    /**
     * Datums of watched outputs: inline and by-hash datums of outputs created in the range, plus by-hash datums of
     * earlier watched outputs whose CBOR first reached yaci in the range. Every lookup is bounded by toBlock. Datums
     * are content-addressed and shared between outputs, so the insert is idempotent; an inline use fills a cbor_md5 a
     * hash-only use left empty.
     */
    private int upsertDatums(Range r) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT au.data_hash, au.inline_datum FROM address_utxo au "
                        + "WHERE au.slot BETWEEN ? AND ? AND au.block BETWEEN ? AND ? "
                        + "  AND (au.data_hash IS NOT NULL OR au.inline_datum IS NOT NULL) "
                        + "  AND (au.owner_addr = ANY (?) "
                        + "       OR EXISTS (SELECT 1 FROM " + schema + ".watched_asset_output w "
                        + "                  WHERE w.tx_hash = au.tx_hash AND w.output_index = au.output_index)) "
                        + "ORDER BY au.block, au.tx_index, au.output_index",
                r.loSlot, r.hiSlot, r.fromBlock, r.toBlock, addresses);

        Map<String, DatumRow> datums = new LinkedHashMap<>();
        Set<String> byHash = new HashSet<>();
        for (Map<String, Object> row : rows) {
            String inline = (String) row.get("inline_datum");
            String dataHash = (String) row.get("data_hash");
            if (inline != null) {
                byte[] cbor = HEX.parseHex(inline);
                datums.put(HEX.formatHex(Blake2bUtil.blake2bHash256(cbor)), new DatumRow(cbor, md5Hex(inline)));
            } else if (dataHash != null) {
                byHash.add(dataHash.toLowerCase(Locale.ROOT));
            }
        }
        // (a) CBOR of by-hash datums of outputs created in the range, as yaci knew it at toBlock: a datum row counts
        // only if it was first seen at or before toBlock's slot, so the result does not depend on how far yaci is ahead.
        byHash.removeAll(datums.keySet());
        if (!byHash.isEmpty()) {
            List<Map<String, Object>> found = jdbc.queryForList(
                    "SELECT hash, datum FROM datum WHERE hash = ANY (?) AND slot <= ?",
                    byHash.toArray(String[]::new), r.hiSlot);
            putByHash(datums, found);
            if (found.size() < byHash.size()) {
                log.debug("dbsync-compat blocks {}..{}: {} datum hashes of new watched outputs have no CBOR in yaci yet",
                        r.fromBlock, r.toBlock, byHash.size() - found.size());
            }
        }

        // (b) CBOR first seen in the range (often the spender's witness set, before Babbage) for a datum hash of a
        // watched output from any block up to toBlock that has no datum row yet. Indexes: yaci's idx_datum_slot for
        // the range; idx_address_utxo_owner_addr (yaci's create-index.sql) for watched-address outputs; the side
        // table plus address_utxo's primary key for watched-asset outputs.
        putByHash(datums, jdbc.queryForList(
                "SELECT d.hash, d.datum FROM datum d "
                        + "WHERE d.slot BETWEEN ? AND ? "
                        + "  AND NOT EXISTS (SELECT 1 FROM " + schema + ".datum x WHERE x.hash = decode(d.hash, 'hex')) "
                        + "  AND d.hash IN (SELECT au.data_hash FROM address_utxo au "
                        + "                 WHERE au.owner_addr = ANY (?) AND au.data_hash IS NOT NULL AND au.block <= ? "
                        + "                 UNION "
                        + "                 SELECT au.data_hash FROM " + schema + ".watched_asset_output w "
                        + "                 JOIN address_utxo au ON au.tx_hash = w.tx_hash AND au.output_index = w.output_index "
                        + "                 WHERE au.data_hash IS NOT NULL AND w.block <= ?)",
                r.loSlot, r.hiSlot, addresses, r.toBlock, r.toBlock));

        List<Object[]> upserts = new ArrayList<>(datums.size());
        for (Map.Entry<String, DatumRow> d : datums.entrySet()) {
            String value;
            try {
                value = DatumJson.toDbSyncJson(d.getValue().cbor());
            } catch (IllegalArgumentException e) {
                // Stored without a value rather than failing the batch: a permanent decode error must not stall the worker.
                log.warn("dbsync-compat: datum {} is not Plutus data, stored without value: {}", d.getKey(), e.getMessage());
                value = null;
            }
            upserts.add(new Object[]{d.getKey(), value, d.getValue().cbor(), d.getValue().cborMd5()});
        }
        jdbc.batchUpdate("INSERT INTO " + schema + ".datum AS d (hash, value, bytes, cbor_md5) "
                + "VALUES (decode(?, 'hex'), ?::jsonb, ?, ?) "
                + "ON CONFLICT (hash) DO UPDATE SET cbor_md5 = coalesce(d.cbor_md5, EXCLUDED.cbor_md5)", upserts);
        return upserts.size();
    }

    /** Adds yaci datum rows (hash, datum hex) not already collected; an inline row, which carries cbor_md5, wins. */
    private static void putByHash(Map<String, DatumRow> datums, List<Map<String, Object>> rows) {
        for (Map<String, Object> row : rows) {
            String cbor = (String) row.get("datum");
            if (cbor != null) {
                datums.putIfAbsent(((String) row.get("hash")).toLowerCase(Locale.ROOT), new DatumRow(HEX.parseHex(cbor), null));
            }
        }
    }

    private static String policyId(String configured) {
        String p = configured.trim().toLowerCase(Locale.ROOT);
        if (!POLICY_ID.matcher(p).matches()) {
            throw new IllegalArgumentException("store.dbsync-compat.watch-policies: '" + configured
                    + "' is not a 56 hex character policy id");
        }
        return p;
    }

    /** md5 of the inline datum's hex text, as the tx_out view computes it to find the datum of an inline datum. */
    private static String md5Hex(String text) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("MD5").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private record Range(long fromBlock, long toBlock, long loSlot, long hiSlot) {
    }

    private record DatumRow(byte[] cbor, String cborMd5) {
    }
}
