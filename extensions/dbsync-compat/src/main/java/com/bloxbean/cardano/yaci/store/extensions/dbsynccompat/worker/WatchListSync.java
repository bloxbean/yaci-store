package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker;

/**
 * Reconciles the side tables with a changed watch list before the worker advances. A no-op until the watch-list
 * backfill is implemented.
 */
public class WatchListSync {

    public void sync() {
        // no-op: the watch-list fingerprint and backfill come in a later change
    }
}
