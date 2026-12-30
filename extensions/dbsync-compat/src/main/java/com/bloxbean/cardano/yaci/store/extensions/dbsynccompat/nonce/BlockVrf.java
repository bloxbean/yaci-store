package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.nonce;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;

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

    @Override
    public boolean equals(Object o) {
        return o instanceof BlockVrf other && slot == other.slot && epochSlot == other.epochSlot && era == other.era
                && Objects.equals(prevHash, other.prevHash) && Arrays.equals(vrfOutput, other.vrfOutput);
    }

    @Override
    public int hashCode() {
        return 31 * Objects.hash(slot, epochSlot, era, prevHash) + Arrays.hashCode(vrfOutput);
    }

    @Override
    public String toString() {
        return "BlockVrf[slot=" + slot + ", epochSlot=" + epochSlot + ", era=" + era + ", prevHash=" + prevHash
                + ", vrfOutput=" + hex(vrfOutput) + "]";
    }

    private static String hex(byte[] b) {
        return b == null ? "null" : HexFormat.of().formatHex(b);
    }
}
