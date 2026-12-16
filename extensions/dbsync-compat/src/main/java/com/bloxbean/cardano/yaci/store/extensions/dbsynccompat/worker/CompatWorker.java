package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker;

import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.DbSyncCompatProperties;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema.IndexBuilder;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema.SchemaInstaller;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema.YaciPreconditions;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.SmartLifecycle;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.ConcurrencyFailureException;

import java.sql.SQLException;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The one thread that keeps the side tables current, outside yaci's block transaction. Each iteration:
 * <ol>
 *     <li>hold the cross-process {@link WorkerLock}, or stand by;</li>
 *     <li>once per process: validate the configuration and install the schema ({@link SchemaInstaller}); a failure
 *     (a bad schema name or watch-list entry, an object in the way, a missing privilege) is retried like any other,
 *     so nothing of the module can fail yaci's startup;</li>
 *     <li>until the {@code cx_*} indexes exist, build them ({@link IndexBuilder}) and advance nothing;</li>
 *     <li>until settled, {@link IndexBuilder#gatherStatistics() gather} the statistics of the expression indexes (never
 *     a gate: a lock held elsewhere leaves them pending for a later iteration);</li>
 *     <li>once per process: check that yaci's tables have no rows the views cannot give ids to
 *     ({@link YaciPreconditions}); while they have, advance nothing and retry on the backoff;</li>
 *     <li>{@link RollbackHandler#check} the checkpoint against yaci's chain;</li>
 *     <li>when the watch list changed, {@link WatchListSync#sync()} it (state {@link WorkerStatus.State#BACKFILLING}
 *     meanwhile), so nothing advances before an added identifier is backfilled;</li>
 *     <li>{@link RangeProcessor#process} up to {@code min(checkpoint + batch, cursor_)} — never past yaci's committed
 *     block;</li>
 *     <li>loop while behind, at once or, while at least a full batch is still behind, after {@code worker.batch-pause}
 *     (zero by default; stop() ends it, a wake-up does not); at yaci's block, sleep until woken
 *     ({@link WakeUpListener}) or the idle wait (5 s) passes.</li>
 * </ol>
 * No exception leaves the loop. {@link ChainMovedException} (yaci rolled back between the check and the batch) and
 * Postgres serialization failures are retried at once, a bounded number of times in a row; anything else is recorded
 * in {@code store_state.data.lastError}, sets {@link WorkerStatus.State#RETRYING} and is retried from the same
 * checkpoint after {@code worker.retry-backoff}, doubling up to 10 minutes. The next success clears the error.
 * Only the lock holder writes {@code store_state}; a process without the lock keeps its error in {@link #status()}.
 *
 * <p>Not auto-started: the module's {@code ApplicationRunner} starts it after the context refresh, once yaci's own
 * migrations have run. {@link #stop()} interrupts the thread and joins it.
 */
@Slf4j
public class CompatWorker implements SmartLifecycle {

    static final Duration DEFAULT_IDLE_WAIT = Duration.ofSeconds(5);
    static final Duration MAX_BACKOFF = Duration.ofMinutes(10);
    static final Duration STOP_TIMEOUT = Duration.ofSeconds(30);
    /** Prompt retries in a row (chain moved, serialization failure) before they back off like any other error. */
    static final int MAX_PROMPT_RETRIES = 10;
    static final String LOCK_HELD = "another instance holds the dbsync-compat worker lock";
    private static final int MAX_ERROR_LENGTH = 2000;

    private final DbSyncCompatProperties properties;
    private final WorkerLock lock;
    private final SchemaInstaller installer;
    private final IndexBuilder indexBuilder;
    private final YaciPreconditions preconditions;
    private final WatchListSync watchListSync;
    private final RollbackHandler rollbackHandler;
    private final RangeProcessor rangeProcessor;
    private final CheckpointStore checkpoints;
    private final CursorReader cursor;
    private final int batchBlocks;
    private final Duration initialBackoff;
    private final Duration batchPause;

    private final Semaphore wake = new Semaphore(0);
    private final AtomicLong wakeUps = new AtomicLong();
    private final AtomicLong errors = new AtomicLong();
    private volatile Duration idleWait = DEFAULT_IDLE_WAIT;
    private volatile WorkerStatus status = new WorkerStatus(WorkerStatus.State.BUILDING_INDEXES, 0, 0, null);
    private volatile boolean running;

    // guarded by this
    private Thread thread;
    private CountDownLatch stopSignal;

    // touched only by the worker thread
    private boolean installed;
    private boolean indexesReady;
    private boolean preconditionsMet;
    private boolean errorMayBeStored = true;
    private Duration backoff;
    private int promptRetries;

    /**
     * Creates the worker; {@link #start()} runs it. A non-positive batch size becomes 1 block, a missing,
     * zero or negative retry backoff becomes 30 seconds, and a missing or negative batch pause becomes zero.
     *
     * @param properties      supplies the batch size, the batch pause and the first retry delay
     * @param lock            the cross-process worker lock
     * @param installer       installs the schema
     * @param indexBuilder    builds the {@code cx_*} indexes and gathers their statistics
     * @param preconditions   checks yaci's tables for rows the views cannot place
     * @param watchListSync   brings the side tables to the configured watch list
     * @param rollbackHandler follows yaci's rollbacks
     * @param rangeProcessor  processes one batch of blocks
     * @param checkpoints     reads and writes the checkpoint and the stored error
     * @param cursor          reads yaci's highest committed block
     */
    public CompatWorker(DbSyncCompatProperties properties, WorkerLock lock, SchemaInstaller installer,
                        IndexBuilder indexBuilder, YaciPreconditions preconditions, WatchListSync watchListSync,
                        RollbackHandler rollbackHandler, RangeProcessor rangeProcessor, CheckpointStore checkpoints,
                        CursorReader cursor) {
        this.properties = properties;
        this.lock = lock;
        this.installer = installer;
        this.indexBuilder = indexBuilder;
        this.preconditions = preconditions;
        this.watchListSync = watchListSync;
        this.rollbackHandler = rollbackHandler;
        this.rangeProcessor = rangeProcessor;
        this.checkpoints = checkpoints;
        this.cursor = cursor;
        this.batchBlocks = Math.max(1, properties.getWorkerBatchBlocks());
        Duration b = properties.getWorkerRetryBackoff();
        this.initialBackoff = b == null || b.isNegative() || b.isZero() ? Duration.ofSeconds(30) : b;
        this.backoff = initialBackoff;
        Duration p = properties.getWorkerBatchPause();
        this.batchPause = p == null || p.isNegative() ? Duration.ZERO : p;
    }

    /**
     * The worker's latest status, as of its last iteration.
     *
     * @return a snapshot, safe to read from any thread
     */
    public WorkerStatus status() {
        return status;
    }

    /**
     * Whether the cx_* expression indexes have their statistics ({@link IndexBuilder#gatherStatistics()}).
     *
     * @return the state {@link IndexBuilder#gatherStatistics()} last reached
     */
    public IndexBuilder.StatisticsState statisticsState() {
        return indexBuilder.statisticsState();
    }

    /**
     * Why the expression indexes' statistics are not present, or null.
     *
     * @return the detail of the last statistics state, or null when there is none
     */
    public String statisticsDetail() {
        return indexBuilder.statisticsDetail();
    }

    /**
     * Failed iterations since this worker was built: each one that set {@link WorkerStatus.State#RETRYING}. Prompt
     * retries (chain moved, serialization failure) count only once they give up and back off.
     *
     * @return the number of failed iterations
     */
    public long errorCount() {
        return errors.get();
    }

    /** Asks the worker to look at yaci's tables now. Never blocks, never throws; extra signals coalesce. */
    public void wakeUp() {
        wakeUps.incrementAndGet();
        if (wake.availablePermits() == 0) {
            wake.release();
        }
    }

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        if (thread != null && thread.isAlive()) {
            log.warn("dbsync-compat: the previous worker thread has not stopped yet; not starting a second one");
            return;
        }
        running = true;
        CountDownLatch signal = new CountDownLatch(1);
        stopSignal = signal;
        thread = new Thread(() -> run(signal), "dbsync-compat-worker");
        thread.setDaemon(true);
        thread.start();
        log.info("dbsync-compat: worker started (batch {} blocks, batch pause {}, retry backoff {})", batchBlocks,
                batchPause, initialBackoff);
    }

    @Override
    public void stop() {
        Thread t;
        synchronized (this) {
            if (!running) {
                return;
            }
            running = false;
            t = thread;
            stopSignal.countDown();
        }
        wake.release();
        t.interrupt();
        try {
            t.join(STOP_TIMEOUT.toMillis());
        } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
        }
        if (t.isAlive()) {
            log.warn("dbsync-compat: the worker thread did not stop within {}; it exits after its current statement",
                    STOP_TIMEOUT);
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /** Started by the module's ApplicationRunner after the context refresh, not by the refresh itself. */
    @Override
    public boolean isAutoStartup() {
        return false;
    }

    private void run(CountDownLatch stopSignal) {
        try {
            while (running) {
                Thread.interrupted(); // a stray interrupt must not turn every wait below into a busy loop
                try {
                    if (iterate()) {
                        idle();
                    } else if (shouldPause()) {
                        await(stopSignal, batchPause);
                    }
                } catch (Throwable t) {
                    if (!running) {
                        break;
                    }
                    try {
                        failed(t, stopSignal);
                    } catch (Throwable _) {
                        // last resort: the handler itself failed (an Error while logging or recording); keep the thread
                        setStatus(WorkerStatus.State.RETRYING, describe(t));
                        await(stopSignal, MAX_BACKOFF);
                    }
                }
            }
        } finally {
            boolean unexpected;
            synchronized (this) {
                unexpected = running;
                running = false;
            }
            if (unexpected) {
                setStatus(WorkerStatus.State.RETRYING, "the dbsync-compat worker thread ended unexpectedly");
                log.error("dbsync-compat: the worker thread ended unexpectedly; start() can start it again");
            }
            lock.release();
            log.info("dbsync-compat: worker stopped");
        }
    }

    /** @return true when there is nothing more to do until yaci commits again */
    private boolean iterate() throws SQLException {
        if (!lock.tryAcquire()) {
            setStatus(WorkerStatus.State.STANDBY, LOCK_HELD);
            return true;
        }
        if (!installed) {
            String previous = status.lastError();
            setStatus(WorkerStatus.State.BUILDING_INDEXES, LOCK_HELD.equals(previous) ? null : previous);
            WatchList.of(properties); // validates the watch list; the installer validates the names
            // before installing: a second schema's first install would reset this database's one checkpoint row
            checkpoints.claim();
            installer.install();
            // again after: a first install (V1) deletes the row, and the claim with it
            checkpoints.claim();
            installed = true;
        }
        if (!indexesReady) {
            String previous = status.lastError();
            setStatus(WorkerStatus.State.BUILDING_INDEXES, LOCK_HELD.equals(previous) ? null : previous);
            if (!indexBuilder.ready() && !indexBuilder.buildMissing()) {
                throw new IllegalStateException("building the cx_* indexes failed (see the log); retrying");
            }
            indexesReady = true;
        }
        // hygiene, never a gate: returns at once once settled, waits for a lock at most its lock timeout, never throws
        indexBuilder.gatherStatistics();
        if (!preconditionsMet) {
            // throws while yaci has rows the views cannot give ids to; retried on the backoff. Once met it stays met:
            // yaci never writes those columns NULL again.
            preconditions.require();
            preconditionsMet = true;
        }
        Checkpoint cp = checkpoints.load();
        Optional<Checkpoint> fork = rollbackHandler.check(cp);
        if (fork.isPresent()) {
            cp = fork.get();
        }
        // after the rollback check, whose deletes do not depend on the watch list: the backfill is fenced on the
        // checkpoint's hash and would fail for good on a checkpoint yaci rolled back past
        if (watchListSync.needsSync()) {
            String previous = status.lastError();
            setStatus(WorkerStatus.State.BACKFILLING, LOCK_HELD.equals(previous) ? null : previous);
            watchListSync.sync();
        }
        long committed = cursor.highestBlock().orElse(0);
        long to = Math.min(cp.block() + batchBlocks, committed);
        if (to > cp.block()) {
            cp = rangeProcessor.process(cp, to);
        }
        long lag = Math.max(0, committed - cp.block());
        succeeded();
        status = new WorkerStatus(lag == 0 ? WorkerStatus.State.CURRENT : WorkerStatus.State.CATCHING_UP,
                cp.block(), lag, null);
        return lag == 0;
    }

    /** After a batch that left at least a full batch behind, with a pause configured. */
    private boolean shouldPause() {
        WorkerStatus s = status;
        return !batchPause.isZero() && s.state() == WorkerStatus.State.CATCHING_UP && s.lagBlocks() >= batchBlocks;
    }

    private void succeeded() {
        if (errorMayBeStored) {
            checkpoints.clearError();
            errorMayBeStored = false;
        }
        backoff = initialBackoff;
        promptRetries = 0;
    }

    private void failed(Throwable t, CountDownLatch stopSignal) {
        if (isPromptRetry(t) && promptRetries < MAX_PROMPT_RETRIES) {
            promptRetries++;
            log.info("dbsync-compat: {}; checking again now", t.getMessage());
            return;
        }
        promptRetries = 0;
        errors.incrementAndGet();
        String error = describe(t);
        setStatus(WorkerStatus.State.RETRYING, error);
        log.warn("dbsync-compat: worker iteration failed, retrying in {}: {}", backoff, error, t);
        // store_state belongs to the lock holder: a process without the lock (a standby that could not even
        // try it) must not mark the active instance's row, which would never clear it; nor must a worker whose schema
        // does not own the row
        if (lock.held() && !(t instanceof SchemaConflictException)) {
            try {
                checkpoints.recordError(error);
                errorMayBeStored = true;
            } catch (Throwable e) {
                log.warn("dbsync-compat: could not record the error in store_state: {}", e.toString());
            }
        }
        await(stopSignal, backoff);
        Duration doubled = backoff.multipliedBy(2);
        backoff = doubled.compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : doubled;
    }

    /** yaci rolled back under the batch, or Postgres aborted it for a concurrent update: normal, retry at once. */
    static boolean isPromptRetry(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause() == c ? null : c.getCause()) {
            if (c instanceof ChainMovedException || c instanceof ConcurrencyFailureException) {
                return true;
            }
            if (c instanceof SQLException sql && ("40001".equals(sql.getSQLState()) || "40P01".equals(sql.getSQLState()))) {
                return true;
            }
        }
        return false;
    }

    private static String describe(Throwable t) {
        Throwable root = NestedExceptionUtils.getMostSpecificCause(t);
        String s = root == t ? t.toString() : t + "; caused by " + root;
        return s.length() > MAX_ERROR_LENGTH ? s.substring(0, MAX_ERROR_LENGTH) : s;
    }

    private void setStatus(WorkerStatus.State state, String lastError) {
        WorkerStatus s = status;
        status = new WorkerStatus(state, s.checkpointBlock(), s.lagBlocks(), lastError);
    }

    /** Sleeps until woken, stopped or the idle wait passes. */
    private void idle() {
        try {
            if (wake.tryAcquire(idleWait.toMillis(), TimeUnit.MILLISECONDS)) {
                wake.drainPermits();
            }
        } catch (InterruptedException _) {
            // stop() interrupts; the loop checks running and clears a stray flag at the top of each pass
            Thread.currentThread().interrupt();
        }
    }

    /** Sleeps for the backoff; wake-ups do not cut it short, stop() does. */
    private static void await(CountDownLatch stopSignal, Duration d) {
        try {
            if (stopSignal.await(d.toMillis(), TimeUnit.MILLISECONDS)) {
                return; // stopped; the loop checks running
            }
        } catch (InterruptedException _) {
            // stop() interrupts; the loop checks running and clears a stray flag at the top of each pass
            Thread.currentThread().interrupt();
        }
    }

    // ---- test hooks ----

    void setIdleWait(Duration idleWait) {
        this.idleWait = idleWait;
    }

    long wakeUps() {
        return wakeUps.get();
    }

    synchronized boolean threadAlive() {
        return thread != null && thread.isAlive();
    }
}
