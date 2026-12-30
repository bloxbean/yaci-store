package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.model;

/**
 * Synthesized db-sync style ids, derived from chain position so no sequence is needed:
 * tx.id = block &lt;&lt; 36 | tx_index &lt;&lt; 24, tx_out.id = tx.id | output_index &lt;&lt; 12,
 * ma_tx_out.id = tx_out.id | position.
 */
public final class Ids {
    private Ids() {
    }

    /**
     * Builds the synthesized {@code tx.id} of a transaction.
     *
     * @param block   block number
     * @param txIndex index of the transaction within its block
     * @return the id, {@code block << 36 | txIndex << 24}
     */
    public static long txId(long block, int txIndex) {
        return (block << 36) | ((long) txIndex << 24);
    }

    /**
     * Builds the synthesized {@code tx_out.id} of an output.
     *
     * @param block       block number
     * @param txIndex     index of the creating transaction within its block
     * @param outputIndex index of the output within its transaction
     * @return the id, the transaction's id {@code | outputIndex << 12}
     */
    public static long txOutId(long block, int txIndex, int outputIndex) {
        return txId(block, txIndex) | ((long) outputIndex << 12);
    }

    /**
     * Builds the synthesized {@code ma_tx_out.id} of one asset entry of an output.
     *
     * @param txOutId the output's {@code tx_out.id}
     * @param position 1-based position among the non-lovelace amounts of the output
     * @return the id, {@code txOutId | position}
     */
    public static long maTxOutId(long txOutId, int position) {
        return txOutId | position;
    }
}
