package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker;

/**
 * A snapshot of the worker, safe to read from any thread.
 *
 * @param state           what the worker is doing
 * @param checkpointBlock the last block processed, as of the last successful iteration
 * @param lagBlocks       yaci's committed block minus the checkpoint, as of the last successful iteration (never
 *                        negative)
 * @param lastError       the error of the last failed iteration, or null after a success
 */
public record WorkerStatus(State state, long checkpointBlock, long lagBlocks, String lastError) {

    /** What the worker is doing. */
    public enum State {
        /** Another process holds the worker lock; this one waits to take over. */
        STANDBY,
        /** Building the {@code cx_*} indexes; nothing is advanced until they exist. */
        BUILDING_INDEXES,
        /** Backfilling identifiers added to the watch list. */
        BACKFILLING,
        /** More than one batch behind yaci, or behind after the last batch. */
        CATCHING_UP,
        /** At yaci's committed block. */
        CURRENT,
        /** The last iteration failed; waiting out the backoff before retrying from the same checkpoint. */
        RETRYING
    }
}
