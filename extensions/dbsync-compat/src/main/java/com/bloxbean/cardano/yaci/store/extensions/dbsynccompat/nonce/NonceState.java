package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.nonce;

import java.util.Arrays;
import java.util.HexFormat;

/**
 * The epoch nonce of {@code epoch} and the rolling state the next epoch's nonce is derived from, as one
 * {@code epoch_nonce} row stores it. A null array is the neutral nonce.
 *
 * @param epoch     epoch the nonce belongs to
 * @param nonce     the epoch nonce (db-sync's {@code epoch_param.nonce})
 * @param evolving  evolving nonce after the last block before {@code epoch}
 * @param candidate candidate nonce after the last block before {@code epoch}
 * @param lab       nonce of the previous block hash of the last block before {@code epoch}: the "last applied block"
 *                  nonce the next epoch's nonce is combined with
 */
public record NonceState(int epoch, byte[] nonce, byte[] evolving, byte[] candidate, byte[] lab) {

    @Override
    public boolean equals(Object o) {
        return o instanceof NonceState other && epoch == other.epoch && Arrays.equals(nonce, other.nonce)
                && Arrays.equals(evolving, other.evolving) && Arrays.equals(candidate, other.candidate)
                && Arrays.equals(lab, other.lab);
    }

    @Override
    public int hashCode() {
        int h = Integer.hashCode(epoch);
        for (byte[] b : new byte[][]{nonce, evolving, candidate, lab}) {
            h = 31 * h + Arrays.hashCode(b);
        }
        return h;
    }

    @Override
    public String toString() {
        return "NonceState[epoch=" + epoch + ", nonce=" + hex(nonce) + ", evolving=" + hex(evolving)
                + ", candidate=" + hex(candidate) + ", lab=" + hex(lab) + "]";
    }

    private static String hex(byte[] b) {
        return b == null ? "null" : HexFormat.of().formatHex(b);
    }
}
