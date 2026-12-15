package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker;

import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.DbSyncCompatProperties;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.nonce.NonceWriter;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema.SchemaInstaller;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;
import java.util.Objects;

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
 * <p>The stored checkpoint is read with a row lock first and must be {@code from}: a compare-and-set, so a process
 * that lost the worker lock cannot move it backwards.
 *
 * <p>The range is processed only if yaci's block at {@code from} still has {@code from}'s hash, read in the same
 * snapshot: a rollback yaci commits after the last {@link RollbackHandler#check} would otherwise stack new-chain
 * blocks on old-chain side rows under a checkpoint whose hash matches yaci, and go undetected for good.
 *
 * <p>The watched rows (outputs, spends, datums of the configured watch list) are written by {@link WatchedRows}, which
 * {@link WatchListSync} shares to backfill an identifier added to the list.
 *
 * <p>When the range reaches into a new epoch, the same transaction writes that epoch's nonce row (and any before it
 * that is missing) through {@link NonceWriter}.
 */
@Slf4j
public class RangeProcessor {

    /** The {@code store_state} row that holds the checkpoint. */
    public static final String STATE_ID = CheckpointStore.STATE_ID;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final CheckpointStore checkpoints;
    private final NonceWriter nonceWriter;
    private final String schema;
    private final WatchedRows watchedRows;
    private final DbSyncCompatProperties properties;
    private volatile WatchedRows.Scope scope;

    /**
     * Creates a processor whose batches run in one repeatable-read transaction each.
     *
     * @param dataSource  yaci's data source
     * @param properties  supplies the extension's schema and the watch list
     * @param nonceWriter writes the epoch nonce rows of the epochs a batch reaches
     */
    public RangeProcessor(DataSource dataSource, DbSyncCompatProperties properties, NonceWriter nonceWriter) {
        this.nonceWriter = nonceWriter;
        this.jdbc = new JdbcTemplate(dataSource);
        this.transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        // the schema and the watch list are checked at use, not here: a bad value must not fail the application's
        // startup; the worker validates them (SchemaInstaller) before it runs a batch
        this.schema = properties.getSchema();
        this.properties = properties;
        this.checkpoints = new CheckpointStore(jdbc, schema);
        this.watchedRows = new WatchedRows(jdbc, schema);
    }

    /**
     * Processes blocks {@code from.block + 1 .. toBlock} and saves the checkpoint at {@code toBlock}.
     *
     * @param from    the checkpoint the batch starts from
     * @param toBlock the last block of the batch
     * @return the new checkpoint; {@code from} itself when {@code toBlock <= from.block}
     * @throws ChainMovedException if the stored checkpoint is not {@code from} (block 0: no checkpoint or one at
     *                             block 0), {@code toBlock} is beyond yaci's highest block (yaci rolled back after the
     *                             cursor was read), or yaci's block at {@code from.block} (above 0) no longer has
     *                             {@code from.blockHash}; nothing is written
     */
    public Checkpoint process(Checkpoint from, long toBlock) {
        if (toBlock <= from.block()) {
            return from;
        }
        SchemaInstaller.requireSafe(schema, "store.dbsync-compat.schema");
        WatchedRows.Scope s = scope;
        if (s == null) {
            s = WatchedRows.Scope.all(WatchList.of(properties));
            scope = s;
        }
        WatchedRows.Scope batchScope = s;
        return transaction.execute(status -> processInTransaction(from, toBlock, batchScope));
    }

    private Checkpoint processInTransaction(Checkpoint from, long toBlock, WatchedRows.Scope scope) {
        // compare-and-set: the stored checkpoint, locked until commit, must be the one the batch starts from, so a
        // worker that lost its lock (and works from a stale checkpoint) can never move it backwards
        Checkpoint stored = checkpoints.loadForUpdate();
        boolean unchanged = from.block() <= 0
                ? stored.block() <= 0
                : stored.block() == from.block() && Objects.equals(stored.blockHash(), from.blockHash());
        if (!unchanged) {
            throw new ChainMovedException("the stored checkpoint is at block " + stored.block() + " (" + stored.blockHash()
                    + "), not at the batch's start block " + from.block() + " (" + from.blockHash()
                    + "): another worker moved it");
        }
        if (from.block() > 0) {
            checkpoints.requireOnYaciChain(from);
        }
        long fromBlock = from.block() + 1;
        Long maxBlock = jdbc.queryForObject("SELECT max(number) FROM block", Long.class);
        if (maxBlock == null || toBlock > maxBlock) {
            // yaci rolled back after the worker read its cursor
            throw new ChainMovedException("toBlock " + toBlock + " is beyond yaci's highest block " + maxBlock);
        }
        // the block of a number is its highest-slot row: a Byron epoch boundary block shares its number with the
        // previous epoch's last main block and comes after it, so a checkpoint at that number covers both
        List<Map<String, Object>> last = jdbc.queryForList(
                "SELECT hash, slot, epoch, era FROM block WHERE number = ? ORDER BY slot DESC LIMIT 1", toBlock);
        if (last.isEmpty()) {
            throw new IllegalStateException("yaci has no block with number " + toBlock);
        }
        WatchedRows.Range r = watchedRows.range(fromBlock, toBlock).orElseThrow(); // toBlock exists, checked above

        int assets = insertMultiAssets(r);
        int assetOutputs = watchedRows.insertAssetOutputs(r, scope);
        int outputs = watchedRows.insertOutputs(r, scope);
        int spends = watchedRows.insertTxIns(r, scope);
        int datums = watchedRows.upsertDatums(r, scope);
        int nonces = writeNonces(last.get(0));

        Checkpoint to = new Checkpoint(toBlock, ((Number) last.get(0).get("slot")).longValue(), (String) last.get(0).get("hash"));
        checkpoints.recordRecent(fromBlock, toBlock);
        checkpoints.save(to);
        log.debug("dbsync-compat blocks {}..{}: {} multi_asset, {} watched asset outputs, {} watched outputs, {} watched spends, "
                + "{} datums, {} epoch nonces", fromBlock, toBlock, assets, assetOutputs, outputs, spends, datums, nonces);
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

    /**
     * Units first minted in the range get the next ids, in (block, tx_index, unit) order, dense from max(id) + 1. The
     * tx_index is the minting transaction's: {@code assets.tx_index} is NULL on rows synced before yaci added it.
     */
    private int insertMultiAssets(WatchedRows.Range r) {
        // max(id) + row_number rather than a sequence: nextval is not rolled back, so a failed batch would leave
        // gaps and the retry would assign different ids than db-sync.
        return jdbc.update("INSERT INTO " + schema + ".multi_asset (id, policy, name, fingerprint, first_block, first_slot) "
                + "SELECT coalesce((SELECT max(id) FROM " + schema + ".multi_asset), 0) "
                + "         + row_number() OVER (ORDER BY f.block, f.tx_index, f.unit), "
                + "       decode(substr(f.unit, 1, 56), 'hex'), decode(substr(f.unit, 57), 'hex'), f.fingerprint, f.block, f.slot "
                + "FROM (SELECT DISTINCT ON (a.unit) a.unit, a.fingerprint, a.block, t.tx_index, a.slot "
                + "      FROM assets a "
                + "      JOIN transaction t ON t.tx_hash = a.tx_hash "
                + "      WHERE a.slot BETWEEN ? AND ? AND a.block BETWEEN ? AND ? AND a.unit <> 'lovelace' "
                + "      ORDER BY a.unit, a.block, t.tx_index) f "
                + "WHERE NOT EXISTS (SELECT 1 FROM " + schema + ".multi_asset m "
                + "                  WHERE m.policy = decode(substr(f.unit, 1, 56), 'hex') "
                + "                    AND m.name = decode(substr(f.unit, 57), 'hex'))",
                r.loSlot(), r.hiSlot(), r.fromBlock(), r.toBlock());
    }
}
