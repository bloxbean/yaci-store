package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.nonce;

/**
 * What one block contributes to the nonce, read from yaci's {@code block} row.
 *
 * @param slot      absolute slot
 * @param epochSlot slot within the epoch
 * @param era       yaci's era number (Byron below 2, Babbage 6, Conway 7)
 * @param prevHash  hex hash of the previous block, or null
 * @param vrfOutput the nonce VRF output: {@code vrf_result.output} from Babbage on, {@code nonce_vrf.output} before;
 *                  null when the block has none
 */
public record BlockVrf(long slot, long epochSlot, int era, String prevHash, byte[] vrfOutput) {
}
