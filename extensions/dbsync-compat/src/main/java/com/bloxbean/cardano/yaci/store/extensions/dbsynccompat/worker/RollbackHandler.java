package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker;

import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.DbSyncCompatProperties;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema.SchemaInstaller;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.Optional;

/**
 * Follows yaci's rollbacks by block hash. yaci deletes and replaces its own rows on a fork; the side tables, written
 * outside yaci's transaction, notice by comparing the checkpoint's block hash with yaci's {@code block} table.
 *
 * <p>On a mismatch the fork point is the highest block recorded in {@code recent_block} (see
 * {@link CheckpointStore}) whose hash yaci still has at that number. In one transaction every side row past the fork
 * is deleted ({@code watched_asset_output}, {@code watched_output}, {@code watched_tx_in}, {@code epoch_nonce} and
 * {@code recent_block} by
 * block, {@code multi_asset} by {@code first_block}) and the checkpoint moves to the fork, so
 * {@link RangeProcessor} then rebuilds exactly what a fresh run over the new chain would. Datum rows are
 * content-addressed and stay. If no stored block matches, the side tables are rebuilt from block 0.
 */
@Slf4j
public class RollbackHandler {

    private static final Checkpoint GENESIS = new Checkpoint(0, 0, null);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final CheckpointStore checkpoints;
    private final String schema;

    /**
     * Creates a handler that deletes side rows in one repeatable-read transaction per rollback.
     *
     * @param dataSource yaci's data source
     * @param properties supplies the extension's schema
     */
    public RollbackHandler(DataSource dataSource, DbSyncCompatProperties properties) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.schema = properties.getSchema(); // checked at use, so a bad name cannot fail the application's startup
        this.checkpoints = new CheckpointStore(jdbc, schema);
    }

    /**
     * Compares the checkpoint with yaci's chain and, on a mismatch, rolls the side tables back to the fork point.
     *
     * @param cp the checkpoint to check
     * @return empty when yaci still has a block numbered {@code cp.block} with {@code cp.blockHash} (or nothing is
     * processed yet; a Byron epoch boundary block committed after a checkpoint at its number's main block keeps it); otherwise the checkpoint at the fork point, after the side rows past it are deleted. A checkpoint block
     * yaci no longer has (rolled back below it, not yet re-synced) counts as a mismatch.
     */
    public Optional<Checkpoint> check(Checkpoint cp) {
        if (cp.block() <= 0 || checkpoints.yaciHasHash(cp.block(), cp.blockHash())) {
            return Optional.empty();
        }
        SchemaInstaller.requireSafe(schema, "store.dbsync-compat.schema");
        return Optional.of(transaction.execute(status -> rollBack(cp)));
    }

    private Checkpoint rollBack(Checkpoint cp) {
        Optional<Checkpoint> match = checkpoints.highestOnYaciChain(cp.block());
        Checkpoint fork;
        if (match.isPresent()) {
            fork = match.get();
        } else {
            log.warn("dbsync-compat: none of the {} recorded block hashes up to block {} is on yaci's chain any more; "
                    + "rebuilding the side tables from block 0", checkpoints.recentCount(), cp.block());
            fork = GENESIS;
        }

        long f = fork.block();
        int assetOutputs = jdbc.update("DELETE FROM " + schema + ".watched_asset_output WHERE block > ?", f);
        int outputs = jdbc.update("DELETE FROM " + schema + ".watched_output WHERE block > ?", f);
        int spends = jdbc.update("DELETE FROM " + schema + ".watched_tx_in WHERE block > ?", f);
        int assets = jdbc.update("DELETE FROM " + schema + ".multi_asset WHERE first_block > ?", f);
        int nonces = jdbc.update("DELETE FROM " + schema + ".epoch_nonce WHERE block > ?", f);

        checkpoints.cutRecent(f);
        checkpoints.save(fork);
        log.info("dbsync-compat: rollback from block {} to fork block {}: deleted {} watched outputs, {} watched asset "
                + "outputs, {} watched spends, {} multi_asset, {} epoch nonces", cp.block(), f, outputs, assetOutputs, spends,
                assets, nonces);
        return fork;
    }
}
