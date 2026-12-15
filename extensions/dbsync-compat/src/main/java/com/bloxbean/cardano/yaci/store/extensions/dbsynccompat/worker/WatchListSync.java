package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker;

import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.DbSyncCompatProperties;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema.SchemaInstaller;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.Optional;
import java.util.function.BiFunction;

/**
 * Reconciles the side tables with a watch list changed since the last run, before the worker advances.
 *
 * <p>The list the side tables were built for is kept in {@code store_state.data.watchList}, with its SHA-256
 * {@code watchFingerprint} (see {@link WatchList}). When the configured list's fingerprint differs, one REPEATABLE
 * READ transaction, holding the checkpoint row lock, and only if yaci still has the checkpoint's block hash:
 * <ul>
 *     <li>deletes the rows of removed identifiers: the {@code watched_asset_output} rows of a removed policy, then
 *     every {@code watched_tx_in} row whose output is neither at a watched address nor holds a watched asset any
 *     more. Datums stay (as on a rollback); {@code multi_asset} is global and is never purged;</li>
 *     <li>inserts the rows of added identifiers for blocks 1 up to the checkpoint, with {@link RangeProcessor}'s
 *     queries ({@link WatchedRows}) limited to those identifiers, in slices of {@code worker.batch-blocks} blocks
 *     that behave like batches, so the side tables end as a run that always watched them would leave them and the
 *     heap holds one slice's rows at a time;</li>
 *     <li>stores the new list and fingerprint, keeping the other keys of {@code data}.</li>
 * </ul>
 * With nothing processed yet (no checkpoint, or block 0), or no list stored by an earlier run, only the list is
 * stored. The checkpoint does not move. A backfill over a long chain is still one long transaction.
 */
@Slf4j
public class WatchListSync {

    static final String FINGERPRINT_KEY = "watchFingerprint";
    static final String LIST_KEY = "watchList";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final CheckpointStore checkpoints;
    private final WatchedRows watchedRows;
    private final String schema;
    private final DbSyncCompatProperties properties;
    private final long sliceBlocks;
    private volatile WatchList configured;
    private volatile String fingerprint;

    /**
     * Creates a sync that runs in one repeatable-read transaction.
     *
     * @param dataSource yaci's data source
     * @param properties supplies the extension's schema, the watch list and the backfill slice size
     */
    public WatchListSync(DataSource dataSource, DbSyncCompatProperties properties) {
        this(dataSource, properties, WatchedRows::new);
    }

    /** @param watchedRows makes the row writer from the JDBC template and the schema; a test hook */
    WatchListSync(DataSource dataSource, DbSyncCompatProperties properties,
                  BiFunction<JdbcTemplate, String, WatchedRows> watchedRows) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        // the schema and the watch list are checked at use, not here: a bad value must not fail the application's
        // startup; the worker validates them (SchemaInstaller) before it syncs
        this.schema = properties.getSchema();
        this.properties = properties;
        this.checkpoints = new CheckpointStore(jdbc, schema);
        this.watchedRows = watchedRows.apply(jdbc, schema);
        this.sliceBlocks = Math.max(1, properties.getWorkerBatchBlocks());
    }

    /**
     * True when the side tables were built for another watch list (or none is recorded yet). One indexed read.
     *
     * @return true when the stored watch-list fingerprint differs from the configured list's, or none is stored
     */
    public boolean needsSync() {
        configured();
        return !fingerprint.equals(checkpoints.dataText(FINGERPRINT_KEY));
    }

    /** The configured list, normalized and validated on first use (with the schema name). */
    private WatchList configured() {
        WatchList c = configured;
        if (c == null) {
            SchemaInstaller.requireSafe(schema, "store.dbsync-compat.schema");
            c = WatchList.of(properties);
            fingerprint = c.fingerprint();
            configured = c;
        }
        return c;
    }

    /**
     * Brings the side tables to the configured watch list; nothing when they are built for it already.
     *
     * @throws ChainMovedException if yaci's block at the checkpoint no longer has the checkpoint's hash; nothing is
     *                             written, and the worker's rollback check runs first next time
     */
    public void sync() {
        if (needsSync()) {
            transaction.executeWithoutResult(status -> syncInTransaction());
        }
    }

    private void syncInTransaction() {
        Checkpoint cp = checkpoints.loadForUpdate();
        if (!needsSync()) {
            return; // another call got here first
        }
        String storedJson = checkpoints.dataText(LIST_KEY);
        if (cp.block() > 0) {
            checkpoints.requireOnYaciChain(cp);
            if (storedJson == null) {
                log.warn("dbsync-compat: no watch list is recorded for the side tables at block {}; "
                        + "assuming they were built for the configured one", cp.block());
            } else {
                WatchList stored = WatchList.fromJson(storedJson);
                purge(stored.minus(configured));
                backfill(configured.minus(stored), cp);
            }
        }
        ObjectNode data = MAPPER.createObjectNode();
        data.put(FINGERPRINT_KEY, fingerprint);
        data.set(LIST_KEY, MAPPER.valueToTree(configured));
        checkpoints.mergeData(data.toString());
    }

    private void purge(WatchList removed) {
        if (removed.isEmpty()) {
            return;
        }
        int assetOutputs = 0;
        if (!removed.policies().isEmpty()) {
            assetOutputs = jdbc.update("DELETE FROM " + schema + ".watched_asset_output "
                    + "WHERE ident IN (SELECT m.id FROM " + schema + ".multi_asset m WHERE encode(m.policy, 'hex') = ANY (?))",
                    (Object) removed.policyArray());
        }
        // an output stays while any identifier still watches it: a remaining watched asset, or a configured address
        // (address_utxo by its primary key)
        int outputs = jdbc.update("DELETE FROM " + schema + ".watched_output o "
                + "WHERE NOT EXISTS (SELECT 1 FROM " + schema + ".watched_asset_output w WHERE w.tx_out_id = o.tx_out_id) "
                + "  AND NOT EXISTS (SELECT 1 FROM address_utxo au "
                + "                  WHERE au.tx_hash = o.tx_hash AND au.output_index = o.output_index "
                + "                    AND au.owner_addr = ANY (?))",
                (Object) configured.addressArray());
        // watched_tx_in.tx_out_id is the spent output's tx id: with the output index it is the output's tx_out id
        int spends = jdbc.update("DELETE FROM " + schema + ".watched_tx_in i "
                + "WHERE NOT EXISTS (SELECT 1 FROM " + schema + ".watched_output o "
                + "                  WHERE o.tx_out_id = i.tx_out_id | (i.tx_out_index::bigint << 12))");
        log.info("dbsync-compat: watch list lost {} addresses and {} policies: deleted {} watched outputs, {} watched asset "
                        + "outputs, {} watched spends",
                removed.addresses().size(), removed.policies().size(), outputs, assetOutputs, spends);
    }

    private void backfill(WatchList added, Checkpoint cp) {
        if (added.isEmpty()) {
            return;
        }
        log.info("dbsync-compat: watch list gained {} addresses and {} policies; backfilling blocks 1..{}",
                added.addresses().size(), added.policies().size(), cp.block());
        WatchedRows.Scope scope = WatchedRows.Scope.added(added);
        int outputs = 0;
        int spends = 0;
        int datums = 0;
        // Slices of worker.batch-blocks, like batches, so the heap holds one slice's rows at a time; each slice sees
        // the rows of the slices before it (spends of earlier outputs, late datum CBOR), as a batch does.
        for (long from = 1; from <= cp.block(); from += sliceBlocks) {
            Optional<WatchedRows.Range> slice = watchedRows.range(from, Math.min(from + sliceBlocks - 1, cp.block()));
            if (slice.isEmpty()) {
                continue; // yaci has no block here (it started syncing later)
            }
            WatchedRows.Range r = slice.get();
            watchedRows.insertAssetOutputs(r, scope);
            outputs += watchedRows.insertOutputs(r, scope);
            spends += watchedRows.insertTxIns(r, scope);
            datums += watchedRows.upsertDatums(r, scope);
        }
        log.info("dbsync-compat: backfill to block {}: {} watched outputs, {} watched spends, {} datums",
                cp.block(), outputs, spends, datums);
    }
}
