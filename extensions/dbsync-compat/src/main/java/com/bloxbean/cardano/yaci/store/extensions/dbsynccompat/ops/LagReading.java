package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.ops;

/**
 * yaci's committed block and the extension's checkpoint, read together, or why they could not be read.
 *
 * @param cursorBlock     yaci's highest committed block ({@code cursor_}); 0 before yaci commits one
 * @param checkpointBlock the last block the side tables are kept to ({@code store_state} row {@code dbsync_compat});
 *                        0 before the first batch
 * @param error           null when both were read
 */
public record LagReading(long cursorBlock, long checkpointBlock, String error) {

    public static LagReading of(long cursorBlock, long checkpointBlock) {
        return new LagReading(cursorBlock, checkpointBlock, null);
    }

    public static LagReading failed(String error) {
        return new LagReading(0, 0, error == null ? "unknown error" : error);
    }

    public boolean ok() {
        return error == null;
    }

    /** Blocks yaci has committed that the side tables do not cover yet; never negative. */
    public long lagBlocks() {
        return Math.max(0, cursorBlock - checkpointBlock);
    }
}
