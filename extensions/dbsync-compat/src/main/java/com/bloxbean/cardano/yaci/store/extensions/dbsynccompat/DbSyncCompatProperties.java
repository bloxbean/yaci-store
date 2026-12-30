package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat;

import lombok.Data;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Plain properties POJO of the dbsync-compat extension. The starter maps {@code store.dbsync-compat.*} into it, which
 * keeps Spring binding annotations out of the extension module.
 */
@Data
public class DbSyncCompatProperties {

    private boolean enabled = false;

    /** Schema that holds the db-sync compatible views and side tables. */
    private String schema = "cexplorer";

    /** Bech32 addresses whose outputs are tracked. */
    private List<String> watchAddresses = new ArrayList<>();

    /** Policy ids (hex) whose assets are tracked. */
    private List<String> watchPolicies = new ArrayList<>();

    /** Names of db-sync indexes to hold on an empty table, for clients that look them up in pg_indexes. */
    private List<String> nameHolderIndexes = new ArrayList<>();

    /** Blocks the worker processes per batch. */
    private int workerBatchBlocks = 500;

    /**
     * Pause after each batch while at least a full batch is still behind (a backfill), so the worker leaves the
     * database to yaci and its readers part of the time; zero (the default) never pauses. Never used within a batch of
     * yaci's tip.
     */
    private Duration workerBatchPause = Duration.ZERO;

    /** First retry delay of the worker after a failure; it doubles and is capped at 10 minutes. */
    private Duration workerRetryBackoff = Duration.ofSeconds(30);

    /** Lag (in blocks) above which health reports it; null means half the security parameter. */
    private Integer lagAlertBlocks;

    /** Creates the properties with their defaults. */
    public DbSyncCompatProperties() {
        // nothing to initialise: every field starts at its default
    }
}
