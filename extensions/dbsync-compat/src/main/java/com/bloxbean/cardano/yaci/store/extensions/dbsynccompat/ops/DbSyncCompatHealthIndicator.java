package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.ops;

import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema.IndexBuilder;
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
 *     the lag cannot be read, or one of yaci's create-index.sql indexes ({@link YaciIndexCheck#INDEXES}) is
 *     missing.</li>
 * </ul>
 * Detail {@code expressionStatistics} ({@link IndexBuilder.StatisticsState}) says whether the cx_* expression indexes
 * have their statistics, with {@code expressionStatisticsWarning} when they have not; it never degrades the status,
 * since the consumer's plans do not depend on them.
 * It never reports {@code DOWN} or {@code OUT_OF_SERVICE}, and never throws: a lagging extension must not fail
 * yaci-store's readiness and get it restarted. Its reads are a cached cursor and checkpoint read ({@link LagProbe})
 * and a cached catalog lookup ({@link YaciIndexCheck}).
 */
public class DbSyncCompatHealthIndicator implements HealthIndicator {

    /** Health status that reports the extension as not current, but leaves the aggregate status {@code UP}. */
    public static final Status DEGRADED = new Status("DEGRADED");

    private final CompatWorker worker;
    private final LagProbe probe;
    private final YaciIndexCheck yaciIndexes;
    private final long lagAlertBlocks;

    /**
     * Creates the indicator over the worker, the lag probe and the yaci index check.
     *
     * @param worker         the worker whose status and index statistics are reported
     * @param probe          reads yaci's committed block and the checkpoint
     * @param yaciIndexes    checks that yaci's create-index.sql indexes exist
     * @param lagAlertBlocks lag in blocks at or over which the status is {@code DEGRADED}
     */
    public DbSyncCompatHealthIndicator(CompatWorker worker, LagProbe probe, YaciIndexCheck yaciIndexes,
                                       long lagAlertBlocks) {
        this.worker = worker;
        this.probe = probe;
        this.yaciIndexes = yaciIndexes;
        this.lagAlertBlocks = lagAlertBlocks;
    }

    /**
     * The lag at which health degrades: {@code store.dbsync-compat.lag.alert-blocks} when set to a positive value,
     * else half the network's security parameter (1080 on mainnet and preprod, 216 on preview), at least 1.
     *
     * @param configured    the configured value, or null when unset
     * @param securityParam the network's security parameter (k)
     * @return the threshold in blocks, at least 1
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
        YaciIndexCheck.Reading indexes = yaciIndexes.read();

        List<String> reasons = new ArrayList<>();
        if (indexes.state() == YaciIndexCheck.IndexState.MISSING) {
            reasons.add("yaci-store's indexes " + String.join(", ", indexes.missing()) + " are missing: create them with"
                    + " yaci-store's create-index.sql; the extension does not build them");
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
                .withDetail("yaciIndexes", indexes.state().name());
        if (!indexes.missing().isEmpty()) {
            b.withDetail("missingYaciIndexes", indexes.missing());
        }
        IndexBuilder.StatisticsState statistics = worker.statisticsState();
        if (statistics != null && !standby) {
            b.withDetail("expressionStatistics", statistics.name());
            String warning = worker.statisticsDetail();
            if (statistics != IndexBuilder.StatisticsState.PRESENT && warning != null) {
                b.withDetail("expressionStatisticsWarning", warning);
            }
        }
        if (status.lastError() != null) {
            b.withDetail("lastError", status.lastError());
        }
        if (!reasons.isEmpty()) {
            b.withDetail("reason", String.join("; ", reasons));
        }
        return b.build();
    }
}
