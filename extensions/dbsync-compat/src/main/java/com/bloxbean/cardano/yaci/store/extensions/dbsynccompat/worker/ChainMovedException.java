package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker;

/**
 * yaci's block at the checkpoint is no longer the one the checkpoint recorded: yaci rolled back below it after the
 * last rollback check. Nothing was written; the caller goes back to {@link RollbackHandler#check(Checkpoint)}.
 */
public class ChainMovedException extends RuntimeException {

    public ChainMovedException(Checkpoint from, String yaciHash) {
        super("checkpoint block " + from.block() + " has hash " + from.blockHash() + " but yaci now has "
                + (yaciHash == null ? "no block" : yaciHash) + " at that number");
    }
}
