package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.ops;

import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker.CheckpointStore;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker.CursorReader;

import java.time.Duration;
import java.util.function.LongSupplier;

/**
 * Reads yaci's committed block and the extension's checkpoint for health and metrics: two single-row reads, done at
 * most once per cache window however often the actuator is scraped. A failed read is returned as a
 * {@link LagReading#failed failed reading} (and cached like a good one), never thrown.
 *
 * <p>The lag is read from the database rather than taken from the worker, so it keeps growing while the worker is
 * stuck retrying, and a standby instance reports the active instance's progress.
 */
public class LagProbe {

    public static final Duration DEFAULT_CACHE = Duration.ofSeconds(5);

    private final CursorReader cursor;
    private final CheckpointStore checkpoints;
    private final long cacheNanos;
    private final LongSupplier nanoTime;

    private LagReading cached; // guarded by this
    private long readAt;       // guarded by this

    public LagProbe(CursorReader cursor, CheckpointStore checkpoints) {
        this(cursor, checkpoints, DEFAULT_CACHE, System::nanoTime);
    }

    LagProbe(CursorReader cursor, CheckpointStore checkpoints, Duration cache, LongSupplier nanoTime) {
        this.cursor = cursor;
        this.checkpoints = checkpoints;
        this.cacheNanos = cache.toNanos();
        this.nanoTime = nanoTime;
    }

    public synchronized LagReading read() {
        long now = nanoTime.getAsLong();
        if (cached == null || now - readAt >= cacheNanos) {
            cached = readNow();
            readAt = now;
        }
        return cached;
    }

    private LagReading readNow() {
        try {
            long committed = cursor.highestBlock().orElse(0);
            long checkpoint = checkpoints.load().block();
            return LagReading.of(committed, checkpoint);
        } catch (Throwable t) {
            return LagReading.failed(t.toString());
        }
    }
}
