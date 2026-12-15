package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.datum.DatumJson;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.model.AssetPositions;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.model.Ids;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * The watched side rows of a block range: watched asset outputs, watched outputs, spends of watched outputs and their
 * datums, read
 * from yaci's committed tables on the caller's transaction. Shared by {@link RangeProcessor} (the whole watch list,
 * the next range) and {@link WatchListSync} (only the identifiers just added, every block up to the checkpoint), so
 * a backfilled identifier gets exactly the rows a run that always watched it would have.
 *
 * <p>yaci's tables are read unqualified, through the connection's current schema; the side tables are in
 * {@code schema}. {@code multi_asset} must already hold every unit of the range.
 *
 * <p>Every tx_index is read from yaci's {@code transaction} row of the same tx_hash (its primary key), and a datum's
 * first-seen slot is the slot of the transaction that created it ({@code datum.created_at_tx}), or {@code datum.slot}
 * when yaci rolled that transaction back (yaci never rolls back datum rows): {@code address_utxo.tx_index} and
 * {@code datum.slot} were added by yaci without a backfill and are NULL on rows synced before.
 */
@Slf4j
class WatchedRows {

    private static final HexFormat HEX = HexFormat.of();

    private final JdbcTemplate jdbc;
    private final String schema;

    WatchedRows(JdbcTemplate jdbc, String schema) {
        this.jdbc = jdbc;
        this.schema = schema;
    }

    /**
     * Blocks {@code fromBlock..toBlock} with their slot bounds (yaci indexes its tables by slot, not block number);
     * empty when yaci has no block in that range.
     *
     * <p>The bounds are the slots of the range's first and last block, each read through the block-number index
     * (slot grows with the block number). A number can have two rows (a Byron epoch boundary block shares its number
     * with the previous epoch's last main block, one slot later): the range covers both. Not min/max(slot) over the range: PostgreSQL answers those by walking the
     * slot index from either end and filtering on the number, which reads every block from the tip down to the range.
     */
    Optional<Range> range(long fromBlock, long toBlock) {
        Map<String, Object> slots = jdbc.queryForMap(
                "SELECT (SELECT slot FROM block WHERE number BETWEEN ? AND ? ORDER BY number, slot LIMIT 1) AS lo, "
                        + "(SELECT slot FROM block WHERE number BETWEEN ? AND ? ORDER BY number DESC, slot DESC LIMIT 1) AS hi",
                fromBlock, toBlock, fromBlock, toBlock);
        if (slots.get("lo") == null) {
            return Optional.empty();
        }
        return Optional.of(new Range(fromBlock, toBlock, ((Number) slots.get("lo")).longValue(),
                ((Number) slots.get("hi")).longValue()));
    }

    /**
     * One row per (output, unit under a scope policy) created in the range. Collateral-return outputs count, as in
     * db-sync's tx_out.
     */
    int insertAssetOutputs(Range r, Scope scope) {
        if (scope.policies().length == 0) {
            return 0;
        }
        // The CTE is materialized so the policy filter runs before decode(), which would fail on 'lovelace'.
        List<Map<String, Object>> rows = jdbc.queryForList(
                "WITH o AS MATERIALIZED ("
                        + "  SELECT au.tx_hash, au.output_index, au.block, t.tx_index, au.slot, au.amounts::text AS amounts, "
                        + "         e.ord, e.el->>'unit' AS unit, (e.el->>'quantity')::numeric AS quantity "
                        + "  FROM address_utxo au "
                        + "  JOIN transaction t ON t.tx_hash = au.tx_hash "
                        + "  CROSS JOIN LATERAL jsonb_array_elements(au.amounts) WITH ORDINALITY e(el, ord) "
                        + "  WHERE au.slot BETWEEN ? AND ? AND au.block BETWEEN ? AND ? "
                        + "    AND left(e.el->>'unit', 56) = ANY (?)) "
                        + "SELECT o.*, m.id AS ident FROM o "
                        + "LEFT JOIN " + schema + ".multi_asset m "
                        + "  ON m.policy = decode(substr(o.unit, 1, 56), 'hex') AND m.name = decode(substr(o.unit, 57), 'hex') "
                        + "ORDER BY o.block, o.tx_index, o.output_index, o.ord",
                r.loSlot(), r.hiSlot(), r.fromBlock(), r.toBlock(), scope.policies());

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
     * One watched_output row per output created in the range at a scope address or holding a scope asset, with its
     * ids. Runs after {@link #insertAssetOutputs}, whose rows carry the asset outputs' ids. In a backfill an output
     * already watched for another identifier is kept as is; in a full-list range a conflict is a bug and fails the batch.
     */
    int insertOutputs(Range r, Scope scope) {
        List<Object> args = new ArrayList<>(List.of(r.loSlot(), r.hiSlot(), r.fromBlock(), r.toBlock(), scope.addresses(),
                r.fromBlock(), r.toBlock()));
        String assetFilter = "";
        if (scope.onlyAdded()) {
            assetFilter = " AND " + identOfScopePolicies("w");
            args.add(scope.policies());
        }
        return jdbc.update("INSERT INTO " + schema + ".watched_output (tx_out_id, tx_id, tx_hash, output_index, block, slot, "
                        + "data_hash) "
                        + "SELECT (t.block << 36) | (t.tx_index::bigint << 24) | (au.output_index::bigint << 12), "
                        + "       (t.block << 36) | (t.tx_index::bigint << 24), au.tx_hash, au.output_index, au.block, au.slot, "
                        + "       au.data_hash "
                        + "FROM address_utxo au "
                        + "JOIN transaction t ON t.tx_hash = au.tx_hash "
                        + "WHERE au.slot BETWEEN ? AND ? AND au.block BETWEEN ? AND ? AND au.owner_addr = ANY (?) "
                        + "UNION "
                        + "SELECT w.tx_out_id, (w.tx_out_id >> 24) << 24, w.tx_hash, w.output_index, w.block, w.slot, "
                        + "       au.data_hash "
                        + "FROM " + schema + ".watched_asset_output w "
                        + "JOIN address_utxo au ON au.tx_hash = w.tx_hash AND au.output_index = w.output_index "
                        + "WHERE w.block BETWEEN ? AND ?" + assetFilter
                        + (scope.onlyAdded() ? " ON CONFLICT DO NOTHING" : ""),
                args.toArray());
    }

    /**
     * Spends in the range of a watched output. The spent output may come from any earlier block, so it is looked up in
     * watched_output, not in this range: {@link #insertOutputs} runs first. A spend already recorded (in a backfill, its
     * output was watched before for another identifier) is kept as is.
     */
    int insertTxIns(Range r, Scope scope) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT st.block AS in_block, st.tx_index AS in_tx_index, st.slot AS in_slot, o.tx_id, o.output_index "
                        + "FROM tx_input ti "
                        + "JOIN " + schema + ".watched_output o ON o.tx_hash = ti.tx_hash AND o.output_index = ti.output_index "
                        + "JOIN transaction st ON st.tx_hash = ti.spent_tx_hash "
                        + "WHERE ti.spent_at_block BETWEEN ? AND ? "
                        + "ORDER BY st.block, st.tx_index, o.tx_out_id",
                r.fromBlock(), r.toBlock());

        List<Object[]> inserts = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            long inBlock = ((Number) row.get("in_block")).longValue();
            inserts.add(new Object[]{
                    Ids.txId(inBlock, ((Number) row.get("in_tx_index")).intValue()),
                    ((Number) row.get("tx_id")).longValue(),
                    ((Number) row.get("output_index")).intValue(),
                    inBlock, row.get("in_slot")});
        }
        // In a full-list range a conflict is a bug and fails the batch; a backfill meets spends already recorded.
        jdbc.batchUpdate("INSERT INTO " + schema + ".watched_tx_in (tx_in_id, tx_out_id, tx_out_index, block, slot) "
                + "VALUES (?, ?, ?, ?, ?)" + (scope.onlyAdded() ? " ON CONFLICT (tx_out_id, tx_out_index) DO NOTHING" : ""),
                inserts);
        return inserts.size();
    }

    /**
     * Datums of watched outputs: inline and by-hash datums of outputs created in the range, plus by-hash datums of
     * earlier watched outputs whose CBOR first reached yaci in the range. Every lookup is bounded by toBlock. Datums
     * are content-addressed and shared between outputs, so the insert is idempotent; an inline use fills a cbor_md5 a
     * hash-only use left empty. In a backfill the outputs of identifiers watched before are read too: their datums are
     * already stored, so this changes nothing.
     */
    int upsertDatums(Range r, Scope scope) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT au.data_hash, au.inline_datum FROM " + schema + ".watched_output o "
                        + "JOIN address_utxo au ON au.tx_hash = o.tx_hash AND au.output_index = o.output_index "
                        + "WHERE o.block BETWEEN ? AND ? "
                        + "  AND (au.data_hash IS NOT NULL OR au.inline_datum IS NOT NULL) "
                        + "ORDER BY o.tx_out_id",
                r.fromBlock(), r.toBlock());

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
        // only if it was first seen at or before toBlock's slot, so the result does not depend on how far yaci is
        // ahead. First seen: the slot of the transaction that created it; datum.slot when yaci rolled that transaction
        // back; with neither, the time is unknown and the row counts as known. Datum and transaction by primary key.
        byHash.removeAll(datums.keySet());
        if (!byHash.isEmpty()) {
            List<Map<String, Object>> found = jdbc.queryForList(
                    "SELECT d.hash, d.datum FROM datum d LEFT JOIN transaction ct ON ct.tx_hash = d.created_at_tx "
                            + "WHERE d.hash = ANY (?) AND coalesce(ct.slot, d.slot, -1) <= ?",
                    byHash.toArray(String[]::new), r.hiSlot());
            putByHash(datums, found);
            if (found.size() < byHash.size()) {
                log.debug("dbsync-compat blocks {}..{}: {} datum hashes of new watched outputs have no CBOR in yaci yet",
                        r.fromBlock(), r.toBlock(), byHash.size() - found.size());
            }
        }

        // (b) CBOR first seen in the range (often the spender's witness set, before Babbage) for a datum hash of a
        // watched output from any block up to toBlock that has no datum row yet: datums created by a transaction of the
        // range (yaci's idx_transaction_slot, then cx_datum_created_at_tx), and datums whose creating transaction yaci
        // rolled back, by datum.slot (yaci's idx_datum_slot). Watched outputs by their stored data_hash
        // (cx_watched_output_data_hash), not by reading every watched output up to toBlock.
        putByHash(datums, jdbc.queryForList(
                "SELECT d.hash, d.datum FROM ("
                        + "  SELECT d.hash, d.datum FROM transaction ct JOIN datum d ON d.created_at_tx = ct.tx_hash "
                        + "  WHERE ct.slot BETWEEN ? AND ? "
                        + "  UNION ALL "
                        + "  SELECT d.hash, d.datum FROM datum d WHERE d.slot BETWEEN ? AND ? "
                        + "    AND NOT EXISTS (SELECT 1 FROM transaction ct WHERE ct.tx_hash = d.created_at_tx)) d "
                        + "WHERE NOT EXISTS (SELECT 1 FROM " + schema + ".datum x WHERE x.hash = decode(d.hash, 'hex')) "
                        + "  AND EXISTS (SELECT 1 FROM " + schema + ".watched_output o WHERE o.data_hash = d.hash AND o.block <= ?)",
                r.loSlot(), r.hiSlot(), r.loSlot(), r.hiSlot(), r.toBlock()));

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

    /** {@code alias.ident} is a unit of one of the scope's policies; one argument, the policies. */
    private String identOfScopePolicies(String alias) {
        // cx_multi_asset_policy_name_hex leads with encode(policy, 'hex')
        return alias + ".ident IN (SELECT m.id FROM " + schema + ".multi_asset m WHERE encode(m.policy, 'hex') = ANY (?))";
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

    /**
     * md5 of the inline datum's hex text, as the tx_out view computes it to find the datum of an inline datum. A lookup
     * key that must equal the view's {@code md5()}, not a security measure: nothing trusts it to resist collisions.
     */
    @SuppressWarnings("java:S4790")
    private static String md5Hex(String text) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("MD5").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    record Range(long fromBlock, long toBlock, long loSlot, long hiSlot) {
    }

    /**
     * Which outputs are watched.
     *
     * @param addresses outputs at these addresses
     * @param policies  outputs holding units of these policies
     * @param onlyAdded false: the whole watch list; true: only identifiers being backfilled, so only
     *                  watched_asset_output rows of {@code policies} become watched outputs, and outputs and spends
     *                  already recorded (watched for another identifier) are kept as they are
     */
    record Scope(String[] addresses, String[] policies, boolean onlyAdded) {

        @Override
        public boolean equals(Object o) {
            return o instanceof Scope other && onlyAdded == other.onlyAdded
                    && Arrays.equals(addresses, other.addresses) && Arrays.equals(policies, other.policies);
        }

        @Override
        public int hashCode() {
            return 31 * (31 * Arrays.hashCode(addresses) + Arrays.hashCode(policies)) + Boolean.hashCode(onlyAdded);
        }

        @Override
        public String toString() {
            return "Scope[addresses=" + Arrays.toString(addresses) + ", policies=" + Arrays.toString(policies)
                    + ", onlyAdded=" + onlyAdded + "]";
        }

        static Scope all(WatchList list) {
            return new Scope(list.addressArray(), list.policyArray(), false);
        }

        static Scope added(WatchList added) {
            return new Scope(added.addressArray(), added.policyArray(), true);
        }
    }

    private record DatumRow(byte[] cbor, String cborMd5) {

        @Override
        public boolean equals(Object o) {
            return o instanceof DatumRow other && Arrays.equals(cbor, other.cbor) && Objects.equals(cborMd5, other.cborMd5);
        }

        @Override
        public int hashCode() {
            return 31 * Arrays.hashCode(cbor) + Objects.hashCode(cborMd5);
        }

        @Override
        public String toString() {
            return "DatumRow[cbor=" + (cbor == null ? "null" : HEX.formatHex(cbor)) + ", cborMd5=" + cborMd5 + "]";
        }
    }
}
