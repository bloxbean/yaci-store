package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;

/**
 * The extension's row in yaci's {@code store_state} (state_id {@value #STATE_ID}), read and written with plain JDBC
 * on the caller's transaction, so a checkpoint move is atomic with the side rows it covers.
 *
 * <p>{@code data} is a JSON object owned by the extension. Under {@value #RECENT_HASHES} it keeps the (block, hash)
 * pairs of the last {@value #RECENT_HASH_LIMIT} processed blocks, oldest first, as {@code [[block, "hash"], ...]};
 * a rollback finds its fork point among them. Every other key is carried over unchanged on each save.
 */
@Slf4j
class CheckpointStore {

    static final String STATE_ID = "dbsync_compat";
    static final String RECENT_HASHES = "recentHashes";
    /** Cardano's security parameter k: no rollback goes deeper. */
    static final int RECENT_HASH_LIMIT = 2160;

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final JdbcTemplate jdbc;

    CheckpointStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** One processed block as yaci had it. */
    record BlockHash(long block, String hash) {
    }

    /** The row's {@code data}, locked for the rest of the transaction; an empty object if there is no row yet. */
    State load() {
        List<String> rows = jdbc.queryForList("SELECT data FROM store_state WHERE state_id = ? FOR UPDATE", String.class, STATE_ID);
        String text = rows.isEmpty() ? null : rows.get(0);
        ObjectNode data = MAPPER.createObjectNode();
        if (text != null && !text.isBlank()) {
            try {
                JsonNode parsed = MAPPER.readTree(text);
                if (parsed instanceof ObjectNode o) {
                    data = o;
                } else {
                    log.warn("dbsync-compat: store_state.data is not a JSON object, starting a new one");
                }
            } catch (JsonProcessingException e) {
                log.warn("dbsync-compat: store_state.data is not JSON, starting a new one: {}", e.getOriginalMessage());
            }
        }
        List<BlockHash> recent = new ArrayList<>();
        for (JsonNode pair : data.path(RECENT_HASHES)) {
            if (pair.isArray() && pair.size() == 2 && pair.get(0).canConvertToLong() && pair.get(1).isTextual()) {
                recent.add(new BlockHash(pair.get(0).asLong(), pair.get(1).asText()));
            }
        }
        return new State(data, recent);
    }

    /**
     * Upserts the checkpoint columns and {@code data} with {@code recent} (trimmed to the newest
     * {@value #RECENT_HASH_LIMIT}) under {@value #RECENT_HASHES}; the other keys of {@code state.data} are kept.
     */
    void save(Checkpoint cp, State state, List<BlockHash> recent) {
        List<BlockHash> kept = recent.size() > RECENT_HASH_LIMIT
                ? recent.subList(recent.size() - RECENT_HASH_LIMIT, recent.size())
                : recent;
        ObjectNode data = state.data().deepCopy();
        ArrayNode pairs = data.putArray(RECENT_HASHES);
        for (BlockHash b : kept) {
            pairs.addArray().add(b.block()).add(b.hash());
        }
        String text;
        try {
            text = MAPPER.writeValueAsString(data);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        jdbc.update("INSERT INTO store_state (state_id, slot, block, block_hash, data, update_datetime) "
                        + "VALUES (?, ?, ?, ?, ?, now()) "
                        + "ON CONFLICT (state_id) DO UPDATE SET slot = EXCLUDED.slot, block = EXCLUDED.block, "
                        + "  block_hash = EXCLUDED.block_hash, data = EXCLUDED.data, update_datetime = EXCLUDED.update_datetime",
                STATE_ID, cp.slot(), cp.block(), cp.blockHash(), text);
    }

    /** {@code data} as stored, and its recent-hash list, oldest first. */
    record State(ObjectNode data, List<BlockHash> recent) {
    }
}
