package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker;

/**
 * How far the side tables have been kept: every block up to and including {@code block} is processed.
 *
 * @param block     yaci block number of the last processed block
 * @param slot      slot of that block
 * @param blockHash yaci's {@code block.hash} of that block, so a later rollback check can compare it; null before
 *                  the first batch
 */
public record Checkpoint(long block, long slot, String blockHash) {
}
