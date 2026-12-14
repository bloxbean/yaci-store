package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.ops;

import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker.CompatWorker;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker.WorkerStatus;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;

import java.util.ArrayList;
import java.util.List;

/**
 * Health contributor {@code dbsyncCompat}: whether the db-sync compatible schema can be trusted to be current.
 * <ul>
 *     <li>{@code UP}: the worker is {@code CURRENT} and the lag (yaci's {@code cursor_} block minus the checkpoint) is
 *     below {@link #lagAlertBlocks the threshold}; or this instance is a {@code STANDBY} (detail
 *     {@code role: standby}), which is passive and reports nothing about the active one's progress.</li>
 *     <li>{@link #DEGRADED}: building indexes, backfilling, catching up, retrying (the reason then carries the error:
 *     an install or configuration problem, an unmet yaci precondition, a failed batch), lag at or over the threshold,
 *     the lag cannot be read, or yaci's {@value OwnerAddrIndexCheck#INDEX} is missing.</li>
 * </ul>
 * It never reports {@code DOWN} or {@code OUT_OF_SERVICE}, and never throws: a lagging extension must not fail
 * yaci-store's readiness and get it restarted. Its reads are a cached cursor and checkpoint read ({@link LagProbe})
 * and a cached catalog lookup ({@link OwnerAddrIndexCheck}).
 */
public class DbSyncCompatHealthIndicator implements HealthIndicator {

    public static final Status DEGRADED = new Status("DEGRADED");

    private final CompatWorker worker;
    private final LagProbe probe;
    private final OwnerAddrIndexCheck ownerIndex;
    private final long lagAlertBlocks;

    public DbSyncCompatHealthIndicator(CompatWorker worker, LagProbe probe, OwnerAddrIndexCheck ownerIndex,
                                       long lagAlertBlocks) {
        this.worker = worker;
        this.probe = probe;
        this.ownerIndex = ownerIndex;
        this.lagAlertBlocks = lagAlertBlocks;
    }

    /**
     * The lag at which health degrades: {@code store.dbsync-compat.lag.alert-blocks} when set to a positive value,
     * else half the network's security parameter (1080 on mainnet and preprod, 216 on preview), at least 1.
     */
    public static long lagAlertBlocks(Integer configured, int securityParam) {
        if (configured != null && configured > 0) {
            return configured;
        }
        return Math.max(1, securityParam / 2);
    }

    @Override
    public Health health() {
        try {
            return evaluate();
        } catch (Throwable t) {
            return Health.status(DEGRADED).withDetail("error", String.valueOf(t)).build();
        }
    }

    private Health evaluate() {
        WorkerStatus status = worker.status();
        if (status == null) {
            return Health.status(DEGRADED).withDetail("error", "the worker reports no status").build();
        }
        boolean standby = status.state() == WorkerStatus.State.STANDBY;
        LagReading lag = probe.read();
        OwnerAddrIndexCheck.IndexState index = ownerIndex.state();

        List<String> reasons = new ArrayList<>();
        if (index == OwnerAddrIndexCheck.IndexState.MISSING) {
            reasons.add("yaci-store's index " + OwnerAddrIndexCheck.INDEX + " on address_utxo is missing: create it with"
                    + " yaci-store's create-index.sql; the extension does not build it");
        }
        if (!standby) {
            if (status.state() != WorkerStatus.State.CURRENT) {
                // the error stays in the reason while the next attempt runs (a retry passes through BUILDING_INDEXES)
                reasons.add("the worker is " + status.state()
                        + (status.lastError() == null ? "" : ": " + status.lastError()));
            }
            if (!lag.ok()) {
                reasons.add("the lag cannot be read");
            } else if (lag.lagBlocks() >= lagAlertBlocks) {
                reasons.add("lag of " + lag.lagBlocks() + " blocks is at or over " + lagAlertBlocks);
            }
        }

        Health.Builder b = Health.status(reasons.isEmpty() ? Status.UP : DEGRADED)
                .withDetail("state", status.state().name())
                .withDetail("role", standby ? "standby" : "active");
        if (lag.ok()) {
            b.withDetail("checkpointBlock", lag.checkpointBlock())
                    .withDetail("cursorBlock", lag.cursorBlock())
                    .withDetail("lagBlocks", lag.lagBlocks());
        } else {
            b.withDetail("checkpointBlock", status.checkpointBlock())
                    .withDetail("lagError", lag.error());
        }
        b.withDetail("lagAlertBlocks", lagAlertBlocks)
                .withDetail("ownerAddrIndex", index.name());
        if (status.lastError() != null) {
            b.withDetail("lastError", status.lastError());
        }
        if (!reasons.isEmpty()) {
            b.withDetail("reason", String.join("; ", reasons));
        }
        return b.build();
    }
}
