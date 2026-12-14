package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker;

import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.DbSyncCompatProperties;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema.SchemaInstaller;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Follows yaci's rollbacks by block hash. yaci deletes and replaces its own rows on a fork; the side tables, written
 * outside yaci's transaction, notice by comparing the checkpoint's block hash with yaci's {@code block} table.
 *
 * <p>On a mismatch the fork point is the highest block of the checkpoint's recent-hash list (see
 * {@link CheckpointStore}) whose hash yaci still has at that number. In one transaction every side row past the fork
 * is deleted ({@code watched_asset_output}, {@code watched_tx_in} and {@code epoch_nonce} by {@code block},
 * {@code multi_asset} by {@code first_block}), the list is cut at the fork and the checkpoint moves there, so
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

    public RollbackHandler(DataSource dataSource, DbSyncCompatProperties properties) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.checkpoints = new CheckpointStore(jdbc);
        this.schema = SchemaInstaller.requireSafe(properties.getSchema(), "store.dbsync-compat.schema");
    }

    /**
     * @return empty when yaci's block at {@code cp.block} still has {@code cp.blockHash} (or nothing is processed
     * yet); otherwise the checkpoint at the fork point, after the side rows past it are deleted. A checkpoint block
     * yaci no longer has (rolled back below it, not yet re-synced) counts as a mismatch.
     */
    public Optional<Checkpoint> check(Checkpoint cp) {
        if (cp.block() <= 0 || (cp.blockHash() != null && cp.blockHash().equals(hashAt(cp.block())))) {
            return Optional.empty();
        }
        return Optional.of(transaction.execute(status -> rollBack(cp)));
    }

    private String hashAt(long block) {
        List<String> hashes = jdbc.queryForList("SELECT hash FROM block WHERE number = ?", String.class, block);
        return hashes.size() == 1 ? hashes.get(0) : null;
    }

    private Checkpoint rollBack(Checkpoint cp) {
        CheckpointStore.State state = checkpoints.load();
        List<CheckpointStore.BlockHash> recent = state.recent();

        // One query over all stored pairs: the highest one yaci still has, not above the checkpoint.
        List<Map<String, Object>> match = jdbc.queryForList(
                "SELECT b.number, b.slot, b.hash "
                        + "FROM unnest(?::bigint[], ?::text[]) AS p(number, hash) "
                        + "JOIN block b ON b.number = p.number AND b.hash = p.hash "
                        + "WHERE p.number <= ? "
                        + "ORDER BY b.number DESC LIMIT 1",
                recent.stream().map(CheckpointStore.BlockHash::block).toArray(Long[]::new),
                recent.stream().map(CheckpointStore.BlockHash::hash).toArray(String[]::new),
                cp.block());

        Checkpoint fork;
        if (match.isEmpty()) {
            log.warn("dbsync-compat: none of the {} stored block hashes up to block {} is on yaci's chain any more; "
                    + "rebuilding the side tables from block 0", recent.size(), cp.block());
            fork = GENESIS;
        } else {
            Map<String, Object> m = match.get(0);
            fork = new Checkpoint(((Number) m.get("number")).longValue(), ((Number) m.get("slot")).longValue(),
                    (String) m.get("hash"));
        }

        long f = fork.block();
        int outputs = jdbc.update("DELETE FROM " + schema + ".watched_asset_output WHERE block > ?", f);
        int spends = jdbc.update("DELETE FROM " + schema + ".watched_tx_in WHERE block > ?", f);
        int assets = jdbc.update("DELETE FROM " + schema + ".multi_asset WHERE first_block > ?", f);
        int nonces = jdbc.update("DELETE FROM " + schema + ".epoch_nonce WHERE block > ?", f);

        checkpoints.save(fork, state, recent.stream().filter(b -> b.block() <= f).toList());
        log.info("dbsync-compat: rollback from block {} to fork block {}: deleted {} watched outputs, {} watched spends, "
                + "{} multi_asset, {} epoch nonces", cp.block(), f, outputs, spends, assets, nonces);
        return fork;
    }
}
