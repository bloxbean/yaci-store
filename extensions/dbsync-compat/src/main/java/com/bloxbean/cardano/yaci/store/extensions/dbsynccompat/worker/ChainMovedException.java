package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker;

/**
 * The chain or the checkpoint moved under a batch: yaci's block at the checkpoint is no longer the one the checkpoint
 * recorded (yaci rolled back below it after the last rollback check), yaci no longer has the batch's last block, or the
 * stored checkpoint is not the one the batch started from. Nothing was written; the caller reloads the checkpoint and
 * goes back to {@link RollbackHandler#check(Checkpoint)}.
 */
public class ChainMovedException extends RuntimeException {

    /**
     * Creates the exception for a checkpoint whose block yaci no longer has under the recorded hash.
     *
     * @param from     the checkpoint that no longer matches
     * @param yaciHash yaci's hash at the checkpoint's block number, or null when yaci has no block with that number
     */
    public ChainMovedException(Checkpoint from, String yaciHash) {
        super("checkpoint block " + from.block() + " has hash " + from.blockHash() + " but yaci now has "
                + (yaciHash == null ? "no block" : yaciHash) + " at that number");
    }

    /**
     * Creates the exception with a message that says how the chain or the checkpoint moved.
     *
     * @param message the detail message
     */
    public ChainMovedException(String message) {
        super(message);
    }
}
