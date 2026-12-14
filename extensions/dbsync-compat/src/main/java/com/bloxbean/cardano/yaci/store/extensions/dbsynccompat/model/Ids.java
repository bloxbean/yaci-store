package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.model;

/**
 * Synthesized db-sync style ids, derived from chain position so no sequence is needed:
 * tx.id = block &lt;&lt; 36 | tx_index &lt;&lt; 24, tx_out.id = tx.id | output_index &lt;&lt; 12,
 * ma_tx_out.id = tx_out.id | position.
 */
public final class Ids {
    private Ids() {
    }

    public static long txId(long block, int txIndex) {
        return (block << 36) | ((long) txIndex << 24);
    }

    public static long txOutId(long block, int txIndex, int outputIndex) {
        return txId(block, txIndex) | ((long) outputIndex << 12);
    }

    /** @param position 1-based position among the non-lovelace amounts of the output */
    public static long maTxOutId(long txOutId, int position) {
        return txOutId | position;
    }
}
