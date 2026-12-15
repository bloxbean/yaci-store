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

    /**
     * Creates a successful reading.
     *
     * @param cursorBlock     yaci's highest committed block
     * @param checkpointBlock the last block the side tables are kept to
     * @return a reading with no error
     */
    public static LagReading of(long cursorBlock, long checkpointBlock) {
        return new LagReading(cursorBlock, checkpointBlock, null);
    }

    /**
     * Creates a reading for a failed read.
     *
     * @param error why the read failed; null becomes {@code "unknown error"}
     * @return a reading with both blocks 0 and the error set
     */
    public static LagReading failed(String error) {
        return new LagReading(0, 0, error == null ? "unknown error" : error);
    }

    /**
     * Tells whether the blocks were read.
     *
     * @return true when there is no error
     */
    public boolean ok() {
        return error == null;
    }

    /**
     * Blocks yaci has committed that the side tables do not cover yet; never negative.
     *
     * @return {@code cursorBlock - checkpointBlock}, or 0 when the checkpoint is ahead
     */
    public long lagBlocks() {
        return Math.max(0, cursorBlock - checkpointBlock);
    }
}
