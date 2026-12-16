package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker;

import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The checkpoint and the block hashes a rollback is checked against, read and written with plain JDBC on the
 * caller's transaction, so they move atomically with the side rows they cover.
 *
 * <p>The checkpoint is the extension's row in yaci's {@code store_state} (state_id {@value #STATE_ID}); its
 * {@code data} is a JSON object owned by the extension, created as {@code {}}; checkpoint writes never touch it, and
 * {@link #recordError}/{@link #clearError} change only its {@code lastError} key (and {@code status}),
 * {@link #mergeData} only the keys it is given ({@link WatchListSync}'s {@code watchFingerprint} and {@code watchList}),
 * {@link #claim()} only {@code schema}: the one row means one dbsync-compat schema per database, and {@code schema} names
 * it. The hashes
 * of the newest {@value #RECENT_BLOCK_LIMIT} processed blocks are in the side table {@code recent_block}.
 */
public class CheckpointStore {

    static final String STATE_ID = "dbsync_compat";
    /** Cardano's security parameter k: no rollback goes deeper. */
    static final int RECENT_BLOCK_LIMIT = 2160;
    /** {@code store_state.status} while the worker is retrying after a failure; null otherwise. */
    static final String RETRYING = "RETRYING";

    private final JdbcTemplate jdbc;
    private final String schema;

    /**
     * Creates a store that reads and writes {@code store_state} over a data source.
     *
     * @param dataSource yaci's data source; {@code store_state} and {@code block} are read through its current schema
     * @param schema     the extension's schema
     */
    public CheckpointStore(DataSource dataSource, String schema) {
        this(new JdbcTemplate(dataSource), schema);
    }

    CheckpointStore(JdbcTemplate jdbc, String schema) {
        this.jdbc = jdbc;
        this.schema = schema;
    }

    /**
     * The saved checkpoint, or block 0 (nothing processed) when there is none yet.
     *
     * @return the checkpoint; slot 0 and a null hash when no checkpoint is saved
     */
    public Checkpoint load() {
        return load("");
    }

    /**
     * {@link #load()}, locking the row until the caller's transaction ends, so no batch moves the checkpoint
     * meanwhile. Locks nothing when there is no row yet.
     */
    Checkpoint loadForUpdate() {
        return load(" FOR UPDATE");
    }

    private Checkpoint load(String lock) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT block, slot, block_hash FROM store_state WHERE state_id = ?" + lock, STATE_ID);
        if (rows.isEmpty() || rows.get(0).get("block") == null) {
            return new Checkpoint(0, 0, null);
        }
        Map<String, Object> r = rows.get(0);
        Number slot = (Number) r.get("slot");
        return new Checkpoint(((Number) r.get("block")).longValue(), slot == null ? 0 : slot.longValue(),
                (String) r.get("block_hash"));
    }

    /**
     * Makes this store's schema the owner of the row, unless another schema already is. Creates the row (without a
     * checkpoint) if there is none, and claims a row that names no schema (one saved before rows named it).
     *
     * @throws SchemaConflictException when the row belongs to another schema; nothing is written then
     */
    void claim() {
        jdbc.update("INSERT INTO store_state (state_id, data, update_datetime) "
                        + "VALUES (?, jsonb_build_object('schema', ?::text)::text, now()) "
                        + "ON CONFLICT (state_id) DO UPDATE SET "
                        + "  data = (coalesce(nullif(store_state.data, '')::jsonb, '{}'::jsonb) || EXCLUDED.data::jsonb)::text, "
                        + "  update_datetime = EXCLUDED.update_datetime "
                        + "WHERE nullif(store_state.data, '')::jsonb ->> 'schema' IS NULL",
                STATE_ID, schema);
        String owner = dataText("schema");
        if (!schema.equals(owner)) {
            throw new SchemaConflictException(owner, schema);
        }
    }

    /**
     * Records a failed iteration: {@code data.lastError} and status {@value #RETRYING}, keeping the other keys of
     * {@code data} and the checkpoint columns. Creates the row (without a checkpoint) if there is none.
     */
    void recordError(String error) {
        jdbc.update("INSERT INTO store_state (state_id, status, data, update_datetime) "
                        + "VALUES (?, '" + RETRYING + "', jsonb_build_object('lastError', ?::text)::text, now()) "
                        + "ON CONFLICT (state_id) DO UPDATE SET status = EXCLUDED.status, "
                        + "  data = (coalesce(nullif(store_state.data, '')::jsonb, '{}'::jsonb) || EXCLUDED.data::jsonb)::text, "
                        + "  update_datetime = EXCLUDED.update_datetime",
                STATE_ID, error);
    }

    /** Clears what {@link #recordError} set, keeping the other keys of {@code data}; no write when nothing is set. */
    void clearError() {
        jdbc.update("UPDATE store_state SET status = NULL, "
                + "  data = (coalesce(nullif(data, '')::jsonb, '{}'::jsonb) - 'lastError')::text, update_datetime = now() "
                + "WHERE state_id = ? AND (status IS NOT NULL OR nullif(data, '')::jsonb -> 'lastError' IS NOT NULL)", STATE_ID);
    }

    /**
     * The value of {@code data.key} as text (a string unquoted, an object or array as JSON), or null when there is no
     * row or no such key.
     */
    String dataText(String key) {
        List<String> v = jdbc.queryForList("SELECT nullif(data, '')::jsonb ->> ? FROM store_state WHERE state_id = ?",
                String.class, key, STATE_ID);
        return v.isEmpty() ? null : v.get(0);
    }

    /**
     * Sets the keys of the JSON object {@code values} in {@code data}, keeping the others and the checkpoint columns.
     * Creates the row (without a checkpoint) if there is none.
     */
    void mergeData(String values) {
        jdbc.update("INSERT INTO store_state (state_id, data, update_datetime) VALUES (?, ?::jsonb::text, now()) "
                        + "ON CONFLICT (state_id) DO UPDATE SET "
                        + "  data = (coalesce(nullif(store_state.data, '')::jsonb, '{}'::jsonb) || EXCLUDED.data::jsonb)::text, "
                        + "  update_datetime = EXCLUDED.update_datetime",
                STATE_ID, values);
    }

    /**
     * yaci's hash of block {@code number}, or null if yaci has no such block. The block of a number is its highest-slot
     * row: a Byron epoch boundary block shares its number with the previous epoch's last main block and comes after it.
     */
    String yaciHash(long number) {
        List<String> hashes = jdbc.queryForList("SELECT hash FROM block WHERE number = ? ORDER BY slot DESC LIMIT 1",
                String.class, number);
        return hashes.isEmpty() ? null : hashes.get(0);
    }

    /**
     * True when yaci has a block with this number and hash: the checkpoint is on yaci's chain. A Byron number can have
     * two rows (the main block, then the epoch boundary block, committed separately); a checkpoint at either is the
     * same point, as the epoch boundary block carries no data. A null hash is never on the chain.
     */
    boolean yaciHasHash(long number, String hash) {
        return hash != null && Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM block WHERE number = ? AND hash = ?)", Boolean.class, number, hash));
    }

    /**
     * @throws ChainMovedException unless yaci has a block with the checkpoint's number and hash
     */
    void requireOnYaciChain(Checkpoint cp) {
        if (!yaciHasHash(cp.block(), cp.blockHash())) {
            throw new ChainMovedException(cp, yaciHash(cp.block()));
        }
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
     * are read) and drops rows older than the newest {@value #RECENT_BLOCK_LIMIT}. One row per number: its
     * highest-slot block, as {@link #yaciHash}.
     */
    void recordRecent(long fromBlock, long toBlock) {
        long lo = Math.max(fromBlock, toBlock - RECENT_BLOCK_LIMIT + 1);
        jdbc.update("INSERT INTO " + schema + ".recent_block (block, hash) "
                + "SELECT DISTINCT ON (number) number, hash FROM block WHERE number BETWEEN ? AND ? "
                + "ORDER BY number, slot DESC "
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
