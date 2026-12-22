package com.bloxbean.cardano.yaci.store.account.service;

/**
 * Limits how far the stake address balance history can be cleaned up, for modules that read that history later.
 */
public interface StakeBalanceCleanupLimitProvider {
    /**
     * @return highest slot that can be used as the stake balance cleanup cutoff, or -1 if nothing can be deleted yet
     */
    long getMaxCleanupSlot();
}
