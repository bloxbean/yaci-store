package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker;

/**
 * The chain or the checkpoint moved under a batch: yaci's block at the checkpoint is no longer the one the checkpoint
 * recorded (yaci rolled back below it after the last rollback check), yaci no longer has the batch's last block, or the
 * stored checkpoint is not the one the batch started from. Nothing was written; the caller reloads the checkpoint and
 * goes back to {@link RollbackHandler#check(Checkpoint)}.
 */
public class ChainMovedException extends RuntimeException {

    public ChainMovedException(Checkpoint from, String yaciHash) {
        super("checkpoint block " + from.block() + " has hash " + from.blockHash() + " but yaci now has "
                + (yaciHash == null ? "no block" : yaciHash) + " at that number");
    }

    public ChainMovedException(String message) {
        super(message);
    }
}
