package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The checkpoint and the block hashes a rollback is checked against, read and written with plain JDBC on the
 * caller's transaction, so they move atomically with the side rows they cover.
 *
 * <p>The checkpoint is the extension's row in yaci's {@code store_state} (state_id {@value #STATE_ID}); its
 * {@code data} is a JSON object owned by the extension, created as {@code {}} and never overwritten here. The hashes
 * of the newest {@value #RECENT_BLOCK_LIMIT} processed blocks are in the side table {@code recent_block}.
 */
class CheckpointStore {

    static final String STATE_ID = "dbsync_compat";
    /** Cardano's security parameter k: no rollback goes deeper. */
    static final int RECENT_BLOCK_LIMIT = 2160;

    private final JdbcTemplate jdbc;
    private final String schema;

    CheckpointStore(JdbcTemplate jdbc, String schema) {
        this.jdbc = jdbc;
        this.schema = schema;
    }

    /** yaci's hash of block {@code number}, or null if yaci has no such block. */
    String yaciHash(long number) {
        List<String> hashes = jdbc.queryForList("SELECT hash FROM block WHERE number = ?", String.class, number);
        return hashes.size() == 1 ? hashes.get(0) : null;
    }

    /** Upserts the checkpoint columns; {@code data} is created as an empty JSON object and otherwise left alone. */
    void save(Checkpoint cp) {
        jdbc.update("INSERT INTO store_state (state_id, slot, block, block_hash, data, update_datetime) "
                        + "VALUES (?, ?, ?, ?, '{}', now()) "
                        + "ON CONFLICT (state_id) DO UPDATE SET slot = EXCLUDED.slot, block = EXCLUDED.block, "
                        + "  block_hash = EXCLUDED.block_hash, data = coalesce(store_state.data, EXCLUDED.data), "
                        + "  update_datetime = EXCLUDED.update_datetime",
                STATE_ID, cp.slot(), cp.block(), cp.blockHash());
    }

    /**
     * Records yaci's hash of every block in {@code fromBlock..toBlock} (only the newest {@value #RECENT_BLOCK_LIMIT}
     * are read) and drops rows older than the newest {@value #RECENT_BLOCK_LIMIT}.
     */
    void recordRecent(long fromBlock, long toBlock) {
        long lo = Math.max(fromBlock, toBlock - RECENT_BLOCK_LIMIT + 1);
        jdbc.update("INSERT INTO " + schema + ".recent_block (block, hash) "
                + "SELECT number, hash FROM block WHERE number BETWEEN ? AND ? "
                + "ON CONFLICT (block) DO UPDATE SET hash = EXCLUDED.hash", lo, toBlock);
        jdbc.update("DELETE FROM " + schema + ".recent_block WHERE block <= ?", toBlock - RECENT_BLOCK_LIMIT);
    }

    /** The highest recorded block at or below {@code atMost} whose hash yaci still has at that number. */
    Optional<Checkpoint> highestOnYaciChain(long atMost) {
        List<Map<String, Object>> match = jdbc.queryForList(
                "SELECT b.number, b.slot, b.hash FROM " + schema + ".recent_block r "
                        + "JOIN block b ON b.number = r.block AND b.hash = r.hash "
                        + "WHERE r.block <= ? ORDER BY r.block DESC LIMIT 1", atMost);
        if (match.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> m = match.get(0);
        return Optional.of(new Checkpoint(((Number) m.get("number")).longValue(), ((Number) m.get("slot")).longValue(),
                (String) m.get("hash")));
    }

    /** Number of recorded blocks; for the rollback log. */
    int recentCount() {
        return jdbc.queryForObject("SELECT count(*) FROM " + schema + ".recent_block", Integer.class);
    }

    /** Drops the recorded hashes of blocks past {@code fork}. */
    void cutRecent(long fork) {
        jdbc.update("DELETE FROM " + schema + ".recent_block WHERE block > ?", fork);
    }
}
