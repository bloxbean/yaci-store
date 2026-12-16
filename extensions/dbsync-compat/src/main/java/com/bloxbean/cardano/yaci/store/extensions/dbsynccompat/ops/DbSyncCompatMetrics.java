package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.ops;

import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker.CompatWorker;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;

import java.util.function.ToDoubleFunction;

/**
 * The extension's meters. With Prometheus naming they are {@code dbsync_compat_lag_blocks},
 * {@code dbsync_compat_checkpoint_block} and {@code dbsync_compat_errors_total}.
 * <ul>
 *     <li>{@value #LAG_BLOCKS}: yaci's committed block minus the checkpoint;</li>
 *     <li>{@value #CHECKPOINT_BLOCK}: the last block the side tables are kept to;</li>
 *     <li>{@value #ERRORS}: failed worker iterations of this process since it started (prompt retries after a yaci
 *     rollback or a serialization failure are not counted until they give up and back off).</li>
 * </ul>
 * The gauges read the cached {@link LagProbe}, so a scrape costs at most one cursor and one checkpoint read per cache
 * window. A value that cannot be read is NaN; nothing is thrown into the registry.
 */
public class DbSyncCompatMetrics implements MeterBinder {

    /** Name of the gauge of blocks yaci has committed that the side tables do not cover yet. */
    public static final String LAG_BLOCKS = "dbsync.compat.lag.blocks";
    /** Name of the gauge of the last block the side tables are kept to. */
    public static final String CHECKPOINT_BLOCK = "dbsync.compat.checkpoint.block";
    /** Name of the counter of failed worker iterations. */
    public static final String ERRORS = "dbsync.compat.errors";

    private final CompatWorker worker;
    private final LagProbe probe;

    /**
     * Creates the binder over the worker and the lag probe.
     *
     * @param worker the worker whose failed iterations are counted
     * @param probe  the cached reader of yaci's committed block and the checkpoint
     */
    public DbSyncCompatMetrics(CompatWorker worker, LagProbe probe) {
        this.worker = worker;
        this.probe = probe;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        Gauge.builder(LAG_BLOCKS, probe, safe(p -> reading(p).lagBlocks()))
                .description("Blocks yaci-store has committed that the db-sync compatible tables do not cover yet")
                .strongReference(true)
                .register(registry);
        Gauge.builder(CHECKPOINT_BLOCK, probe, safe(p -> reading(p).checkpointBlock()))
                .description("Last block the db-sync compatible tables are kept to")
                .strongReference(true)
                .register(registry);
        FunctionCounter.builder(ERRORS, worker, safe(CompatWorker::errorCount))
                .description("Failed dbsync-compat worker iterations")
                .register(registry);
    }

    private static LagReading reading(LagProbe probe) {
        LagReading r = probe.read();
        if (!r.ok()) {
            throw new IllegalStateException(r.error());
        }
        return r;
    }

    private static <T> ToDoubleFunction<T> safe(ToDoubleFunction<T> f) {
        return t -> {
            try {
                return f.applyAsDouble(t);
            } catch (Throwable _) {
                return Double.NaN;
            }
        };
    }
}
