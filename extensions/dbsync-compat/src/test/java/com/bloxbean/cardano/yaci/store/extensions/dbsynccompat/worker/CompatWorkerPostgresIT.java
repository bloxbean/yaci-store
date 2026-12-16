package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker;

import com.bloxbean.cardano.yaci.store.events.EventMetadata;
import com.bloxbean.cardano.yaci.store.events.internal.CommitEvent;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.DbSyncCompatProperties;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema.IndexBuilder;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema.SchemaInstaller;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema.YaciPreconditions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.event.TransactionalEventListenerFactory;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The worker loop against a real Postgres: batching up to {@code cursor_}, the rollback check, errors that never
 * escape, the wake-up after a yaci commit, the cross-process lock, and the prompt retries.
 */
@Testcontainers(disabledWithoutDocker = true)
class CompatWorkerPostgresIT {

    private static final String YACI_SCHEMA = "yaci_store";
    private static final Duration SETTLE = Duration.ofSeconds(60);

    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16");

    private DriverManagerDataSource yaciDs;
    private JdbcTemplate jdbc;
    private DbSyncCompatProperties properties;
    private final List<CompatWorker> workers = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        JdbcTemplate admin = new JdbcTemplate(new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword()));
        admin.execute("drop schema if exists cexplorer cascade");
        admin.execute("drop schema if exists cexplorer_b cascade");
        admin.execute("drop schema if exists " + YACI_SCHEMA + " cascade");
        admin.execute("create schema " + YACI_SCHEMA);

        String sep = PG.getJdbcUrl().contains("?") ? "&" : "?";
        yaciDs = new DriverManagerDataSource(PG.getJdbcUrl() + sep + "currentSchema=" + YACI_SCHEMA,
                PG.getUsername(), PG.getPassword());
        try (Connection c = yaciDs.getConnection()) {
            ScriptUtils.executeSqlScript(c, new ClassPathResource("yaci-tables.sql"));
        }
        properties = new DbSyncCompatProperties();
        properties.setWorkerBatchBlocks(500);
        properties.setWorkerRetryBackoff(Duration.ofMillis(50));
        new SchemaInstaller(yaciDs, properties).install();
        jdbc = new JdbcTemplate(yaciDs);
    }

    @AfterEach
    void tearDown() {
        workers.forEach(CompatWorker::stop);
    }

    @Test
    void catchesUpInBatches() {
        addBlocks(1, 2000);
        setCursor(2000);
        CountingProcessor processor = new CountingProcessor();
        CompatWorker worker = worker(processor, Duration.ofMinutes(5));

        worker.start();

        await().atMost(SETTLE).until(() -> worker.status().state() == WorkerStatus.State.CURRENT);
        assertThat(checkpointBlock()).isEqualTo(2000);
        assertThat(processor.toBlocks).containsExactly(500L, 1000L, 1500L, 2000L);
        assertThat(worker.status().lagBlocks()).isZero();
        assertThat(worker.status().lastError()).isNull();

        // the idle wait is 5 minutes: only the wake-up after yaci's next commit makes it move now
        addBlocks(2001, 2010);
        setCursor(2010);
        worker.wakeUp();
        await().atMost(Duration.ofSeconds(10)).until(() -> checkpointBlock() == 2010);
        assertThat(processor.toBlocks).containsExactly(500L, 1000L, 1500L, 2000L, 2010L);
    }

    /**
     * The checkpoint is one row per database, so one dbsync-compat schema per database: a worker for a second schema
     * refuses to start, before its install could reset the first schema's checkpoint, and leaves that row alone.
     */
    @Test
    void aSecondSchemaInTheSameDatabaseRefusesToStart() {
        addBlocks(1, 600);
        setCursor(600);
        CompatWorker first = worker(new CountingProcessor(), Duration.ofMinutes(5));
        first.start();
        await().atMost(SETTLE).until(() -> first.status().state() == WorkerStatus.State.CURRENT);
        assertThat(jdbc.queryForObject("select data::jsonb ->> 'schema' from store_state where state_id = 'dbsync_compat'",
                String.class)).isEqualTo("cexplorer");

        DbSyncCompatProperties other = new DbSyncCompatProperties();
        other.setSchema("cexplorer_b");
        other.setWorkerRetryBackoff(Duration.ofMillis(50));
        CompatWorker second = new CompatWorker(other, new WorkerLock(yaciDs, "cexplorer_b"),
                new SchemaInstaller(yaciDs, other), new IndexBuilder(yaciDs), new YaciPreconditions(yaciDs),
                new WatchListSync(yaciDs, other), new RollbackHandler(yaciDs, other), new RangeProcessor(yaciDs, other, RangeProcessorPostgresIT.nonceWriter(yaciDs, other)),
                new CheckpointStore(yaciDs, "cexplorer_b"), new CursorReader(yaciDs, 1L));
        workers.add(second);
        second.start();

        await().atMost(SETTLE).until(() -> second.status().state() == WorkerStatus.State.RETRYING);
        assertThat(second.status().lastError()).contains("cexplorer").contains("one dbsync-compat schema per database");
        assertThat(jdbc.queryForObject("select to_regclass('cexplorer_b.watched_output') is null", Boolean.class)).isTrue();
        assertThat(checkpointBlock()).isEqualTo(600);
        assertThat(storedLastError()).isNull();
        assertThat(first.status().state()).isEqualTo(WorkerStatus.State.CURRENT);
    }

    /** A checkpoint saved before the row named its schema (an existing install) is kept and claimed, not reset. */
    @Test
    void claimsAnExistingCheckpointThatNamesNoSchema() {
        addBlocks(1, 600);
        setCursor(600);
        new CheckpointStore(yaciDs, "cexplorer").save(new Checkpoint(500, 5000, String.format("%064x", 500)));
        CountingProcessor processor = new CountingProcessor();
        CompatWorker worker = worker(processor, Duration.ofMinutes(5));

        worker.start();

        await().atMost(SETTLE).until(() -> worker.status().state() == WorkerStatus.State.CURRENT);
        assertThat(processor.toBlocks).containsExactly(600L);
        assertThat(jdbc.queryForObject("select data::jsonb ->> 'schema' from store_state where state_id = 'dbsync_compat'",
                String.class)).isEqualTo("cexplorer");
    }

    /** While a full batch is still behind, the worker pauses worker.batch-pause after each batch. */
    @Test
    void pausesBetweenBatchesWhileAFullBatchIsBehind() {
        properties.setWorkerBatchPause(Duration.ofMillis(400));
        addBlocks(1, 2000);
        setCursor(2000);
        CountingProcessor processor = new CountingProcessor();
        CompatWorker worker = worker(processor, Duration.ofMinutes(5));

        worker.start();

        await().atMost(SETTLE).until(() -> worker.status().state() == WorkerStatus.State.CURRENT);
        assertThat(processor.toBlocks).containsExactly(500L, 1000L, 1500L, 2000L);
        // after 500, 1000 and 1500 at least a full batch was still behind; after 2000 nothing was
        for (int i = 1; i < processor.startedAt.size(); i++) {
            assertThat(processor.startedAt.get(i) - processor.endedAt.get(i - 1))
                    .as("gap before batch %d", i + 1).isGreaterThanOrEqualTo(400L);
        }
    }

    /** Less than a full batch behind (at the tip, or after a wake-up) the worker never pauses. */
    @Test
    void neverPausesWithLessThanAFullBatchBehind() {
        properties.setWorkerBatchPause(Duration.ofMinutes(5));
        addBlocks(1, 499);
        setCursor(499);
        CountingProcessor processor = new CountingProcessor();
        CompatWorker worker = worker(processor, Duration.ofMinutes(5));

        worker.start();
        await().atMost(SETTLE).until(() -> worker.status().state() == WorkerStatus.State.CURRENT);

        addBlocks(500, 510);
        setCursor(510);
        worker.wakeUp();
        await().atMost(Duration.ofSeconds(10)).until(() -> checkpointBlock() == 510);
        assertThat(processor.toBlocks).containsExactly(499L, 510L);
    }

    /** stop() ends a pause at once; a wake-up does not. */
    @Test
    void stopEndsAPauseAtOnce() {
        properties.setWorkerBatchPause(Duration.ofMinutes(5));
        addBlocks(1, 2000);
        setCursor(2000);
        CountingProcessor processor = new CountingProcessor();
        CompatWorker worker = worker(processor, Duration.ofMinutes(5));

        worker.start();
        await().atMost(SETTLE).until(() -> processor.toBlocks.size() == 1);
        worker.wakeUp();
        await().pollDelay(Duration.ofMillis(500)).atMost(SETTLE).until(() -> true);
        assertThat(processor.toBlocks).containsExactly(500L);
        assertThat(worker.status().state()).isEqualTo(WorkerStatus.State.CATCHING_UP);

        long t0 = System.nanoTime();
        worker.stop();
        assertThat(Duration.ofNanos(System.nanoTime() - t0)).isLessThan(Duration.ofSeconds(5));
        assertThat(worker.threadAlive()).isFalse();
    }

    @Test
    void neverProcessesBeyondCursor() {
        addBlocks(1, 100);
        setCursor(40);
        CountingProcessor processor = new CountingProcessor();
        CompatWorker worker = worker(processor, Duration.ofMillis(100));

        worker.start();

        await().atMost(SETTLE).until(() -> worker.status().state() == WorkerStatus.State.CURRENT);
        assertThat(checkpointBlock()).isEqualTo(40);
        assertThat(processor.toBlocks).containsExactly(40L);
    }

    @Test
    void checkpointAboveCursor() {
        addBlocks(1, 50);
        setCursor(50);
        CountingProcessor processor = new CountingProcessor();
        new RangeProcessor(yaciDs, properties, RangeProcessorPostgresIT.nonceWriter(yaciDs, properties))
                .process(new Checkpoint(0, 0, null), 50);
        assertThat(checkpointBlock()).isEqualTo(50);
        // a snapshot restore takes yaci back to block 30
        jdbc.update("delete from block where number > 30");
        setCursor(30);
        CompatWorker worker = worker(processor, Duration.ofMillis(100));

        worker.start();

        await().atMost(SETTLE).until(() -> worker.status().state() == WorkerStatus.State.CURRENT);
        assertThat(checkpointBlock()).isLessThanOrEqualTo(30);
        assertThat(jdbc.queryForObject("select max(block) from cexplorer.recent_block", Long.class)).isLessThanOrEqualTo(30);
        assertThat(worker.status().lastError()).isNull();
        assertThat(storedLastError()).isNull();
        assertThat(worker.threadAlive()).isTrue();
    }

    @Test
    void errorNeverEscapes() {
        addBlocks(1, 20);
        setCursor(20);
        CountingProcessor processor = new CountingProcessor();
        processor.failing.set(true);
        CompatWorker worker = worker(processor, Duration.ofMinutes(5));

        worker.start();

        await().atMost(SETTLE).until(() -> worker.status().state() == WorkerStatus.State.RETRYING
                && processor.calls.get() >= 3);
        assertThat(worker.status().lastError()).contains("boom");
        assertThat(storedLastError()).contains("boom");
        assertThat(worker.errorCount()).isGreaterThanOrEqualTo(3); // every failed iteration counts
        assertThat(jdbc.queryForObject("select status from store_state where state_id = 'dbsync_compat'", String.class))
                .isEqualTo("RETRYING");
        assertThat(worker.threadAlive()).isTrue();

        // a yaci block transaction that publishes CommitEvent commits normally and only wakes the worker
        try (AnnotationConfigApplicationContext yaci = yaciContext(worker)) {
            TransactionTemplate tx = new TransactionTemplate(yaci.getBean(PlatformTransactionManager.class));
            long before = worker.wakeUps();
            // a rolled-back yaci transaction wakes nobody
            tx.executeWithoutResult(s -> {
                yaci.publishEvent(new CommitEvent<>(EventMetadata.builder().block(21).build(), List.of()));
                s.setRollbackOnly();
            });
            assertThat(worker.wakeUps()).isEqualTo(before);
            tx.executeWithoutResult(s -> {
                jdbc.update("insert into block (hash, number, slot, epoch, epoch_slot, block_time, no_of_txs, era) "
                        + "values (lpad(to_hex(21), 64, '0'), 21, 210, 0, 210, 1021, 0, 6)");
                yaci.publishEvent(new CommitEvent<>(EventMetadata.builder().block(21).build(), List.of()));
            });
            assertThat(worker.wakeUps()).isEqualTo(before + 1);
        }
        assertThat(jdbc.queryForObject("select count(*) from block where number = 21", Integer.class)).isEqualTo(1);
        assertThat(worker.threadAlive()).isTrue();

        // once the cause is gone the worker catches up and clears the error, keeping other data keys
        jdbc.update("update store_state set data = (data::jsonb || '{\"other\":1}')::text where state_id = 'dbsync_compat'");
        processor.failing.set(false);
        await().atMost(SETTLE).until(() -> worker.status().state() == WorkerStatus.State.CURRENT);
        assertThat(checkpointBlock()).isEqualTo(20);
        assertThat(worker.status().lastError()).isNull();
        assertThat(storedLastError()).isNull();
        assertThat(jdbc.queryForObject("select data::jsonb ->> 'other' from store_state where state_id = 'dbsync_compat'", String.class))
                .isEqualTo("1");
        assertThat(jdbc.queryForObject("select status from store_state where state_id = 'dbsync_compat'", String.class)).isNull();
    }

    @Test
    void chainMovedAndSerializationFailuresRetryWithoutBackoff() {
        addBlocks(1, 20);
        setCursor(20);
        properties.setWorkerRetryBackoff(Duration.ofHours(1)); // a backoff would never finish within the test
        AtomicInteger calls = new AtomicInteger();
        RangeProcessor processor = new RangeProcessor(yaciDs, properties, RangeProcessorPostgresIT.nonceWriter(yaciDs, properties)) {
            @Override
            public Checkpoint process(Checkpoint from, long toBlock) {
                switch (calls.incrementAndGet()) {
                    case 1 -> throw new ChainMovedException(from, "ff");
                    case 2 -> throw new PessimisticLockingFailureException("could not serialize access"); // what Spring translates 40001 to
                    default -> {
                        return super.process(from, toBlock);
                    }
                }
            }
        };
        CompatWorker worker = worker(processor, Duration.ofMinutes(5));

        worker.start();

        await().atMost(SETTLE).until(() -> worker.status().state() == WorkerStatus.State.CURRENT);
        assertThat(calls.get()).isEqualTo(3);
        assertThat(checkpointBlock()).isEqualTo(20);
        assertThat(storedLastError()).isNull();
        assertThat(worker.errorCount()).isZero(); // prompt retries are not errors
    }

    @Test
    void waitsForIndexesAndRetriesTheirBuild() {
        addBlocks(1, 20);
        setCursor(20);
        AtomicInteger builds = new AtomicInteger();
        IndexBuilder flaky = new IndexBuilder(yaciDs) {
            @Override
            public boolean buildMissing() {
                return builds.incrementAndGet() >= 3 && super.buildMissing();
            }
        };
        CountingProcessor processor = new CountingProcessor();
        CompatWorker worker = worker(flaky, processor, Duration.ofMinutes(5));
        worker.start();

        await().atMost(SETTLE).until(() -> worker.status().state() == WorkerStatus.State.CURRENT);
        assertThat(builds.get()).isEqualTo(3);
        assertThat(processor.toBlocks).containsExactly(20L);
        assertThat(new IndexBuilder(yaciDs).ready()).isTrue();
    }

    /**
     * Statistics of the cx_* expression indexes never stall the worker: while they stay PENDING (a lock held elsewhere)
     * it advances to CURRENT, asks again on later iterations, and reports the state.
     */
    @Test
    void pendingExpressionStatisticsNeverStallTheWorker() {
        addBlocks(1, 20);
        setCursor(20);
        AtomicInteger asks = new AtomicInteger();
        IndexBuilder locked = new IndexBuilder(yaciDs) {
            @Override
            public StatisticsState gatherStatistics() {
                asks.incrementAndGet();
                return StatisticsState.PENDING;
            }

            @Override
            public StatisticsState statisticsState() {
                return StatisticsState.PENDING;
            }
        };
        CountingProcessor processor = new CountingProcessor();
        CompatWorker worker = worker(locked, processor, Duration.ofMillis(50));
        worker.start();

        await().atMost(SETTLE).until(() -> worker.status().state() == WorkerStatus.State.CURRENT && asks.get() >= 3);
        assertThat(processor.toBlocks).containsExactly(20L);
        assertThat(worker.statisticsState()).isEqualTo(IndexBuilder.StatisticsState.PENDING);
    }

    @Test
    void secondInstanceStandsByUntilTheLockIsFree() {
        addBlocks(1, 20);
        setCursor(20);
        CountingProcessor first = new CountingProcessor();
        CountingProcessor second = new CountingProcessor();
        CompatWorker a = worker(first, Duration.ofMillis(100));
        CompatWorker b = worker(second, Duration.ofMillis(100));

        a.start();
        await().atMost(SETTLE).until(() -> a.status().state() == WorkerStatus.State.CURRENT);
        b.start();
        await().atMost(SETTLE).until(() -> b.status().state() == WorkerStatus.State.STANDBY);
        assertThat(b.status().lastError()).contains("another instance");
        assertThat(storedLastError()).isNull(); // a standby instance does not touch the active one's state

        // stopped before the new blocks arrive, so only the standby instance can process them
        a.stop();
        assertThat(a.threadAlive()).isFalse();
        addBlocks(21, 30);
        setCursor(30);

        await().atMost(SETTLE).until(() -> b.status().state() == WorkerStatus.State.CURRENT && checkpointBlock() == 30);
        assertThat(second.toBlocks).containsExactly(30L);
        assertThat(first.toBlocks).containsExactly(20L);
    }

    @Test
    void stopJoinsTheThreadAndReleasesTheLock() {
        addBlocks(1, 20);
        setCursor(20);
        CompatWorker worker = worker(new CountingProcessor(), Duration.ofMinutes(5));
        worker.start();
        await().atMost(SETTLE).until(() -> worker.status().state() == WorkerStatus.State.CURRENT);

        worker.stop();

        assertThat(worker.isRunning()).isFalse();
        assertThat(worker.threadAlive()).isFalse();
        assertThat(jdbc.queryForObject("select count(*) from pg_locks where locktype = 'advisory'", Integer.class)).isZero();
    }

    /** An Error from the batch and then from recording it must not end the thread. */
    @Test
    void errorsThrownWhileHandlingAFailureDoNotKillTheThread() {
        addBlocks(1, 20);
        setCursor(20);
        AtomicBoolean fatal = new AtomicBoolean(true);
        AtomicInteger recordErrors = new AtomicInteger();
        RangeProcessor processor = new RangeProcessor(yaciDs, properties, RangeProcessorPostgresIT.nonceWriter(yaciDs, properties)) {
            @Override
            public Checkpoint process(Checkpoint from, long toBlock) {
                if (fatal.get()) {
                    throw new AssertionError("fatal in batch");
                }
                return super.process(from, toBlock);
            }
        };
        CheckpointStore store = new CheckpointStore(yaciDs, properties.getSchema()) {
            @Override
            void recordError(String error) {
                if (recordErrors.incrementAndGet() <= 2) {
                    throw new Error("simulated while recording");
                }
                super.recordError(error);
            }
        };
        CompatWorker worker = worker(new IndexBuilder(yaciDs), processor, store, new WorkerLock(yaciDs, properties.getSchema()),
                Duration.ofMinutes(5));

        worker.start();

        await().atMost(SETTLE).until(() -> recordErrors.get() >= 3);
        assertThat(worker.threadAlive()).isTrue();
        assertThat(worker.isRunning()).isTrue();
        assertThat(worker.status().state()).isEqualTo(WorkerStatus.State.RETRYING);
        assertThat(worker.status().lastError()).contains("fatal in batch");

        fatal.set(false);
        await().atMost(SETTLE).until(() -> worker.status().state() == WorkerStatus.State.CURRENT);
        assertThat(checkpointBlock()).isEqualTo(20);
    }

    /** A standby that cannot even reach the database never writes the active instance's store_state. */
    @Test
    void standbyLockFailureLeavesStoreStateUntouched() {
        addBlocks(1, 20);
        setCursor(20);
        CompatWorker active = worker(new CountingProcessor(), Duration.ofMillis(100));
        active.start();
        await().atMost(SETTLE).until(() -> active.status().state() == WorkerStatus.State.CURRENT);
        String before = jdbc.queryForObject("select coalesce(status, '-') || '|' || data from store_state where state_id = 'dbsync_compat'",
                String.class);

        DataSource unreachable = new DelegatingDataSource(yaciDs) {
            @Override
            public Connection getConnection() throws SQLException {
                throw new SQLException("connection refused (simulated)", "08001");
            }
        };
        CountingProcessor standbyProcessor = new CountingProcessor();
        CompatWorker standby = worker(new IndexBuilder(yaciDs), standbyProcessor, new CheckpointStore(yaciDs, properties.getSchema()),
                new WorkerLock(unreachable, properties.getSchema()), Duration.ofMillis(100));
        standby.start();

        await().atMost(SETTLE).until(() -> standby.status().state() == WorkerStatus.State.RETRYING);
        assertThat(standby.status().lastError()).contains("connection refused");
        await().pollDelay(Duration.ofMillis(500)).atMost(SETTLE).until(() -> true); // several failed attempts
        assertThat(jdbc.queryForObject("select coalesce(status, '-') || '|' || data from store_state where state_id = 'dbsync_compat'",
                String.class)).isEqualTo(before);
        assertThat(storedLastError()).isNull();
        assertThat(standbyProcessor.calls.get()).isZero();
        assertThat(standby.threadAlive()).isTrue();
    }

    /**
     * A changed watch list is synced (state BACKFILLING) after the rollback check and before anything advances; the
     * worker then catches up as usual.
     */
    @Test
    void backfillsAChangedWatchListBeforeAdvancing() {
        addBlocks(1, 30);
        setCursor(20);
        new WatchListSync(yaciDs, properties).sync();
        new RangeProcessor(yaciDs, properties, RangeProcessorPostgresIT.nonceWriter(yaciDs, properties))
                .process(new Checkpoint(0, 0, null), 20);
        setCursor(30);
        properties.setWatchAddresses(List.of("addr_test1added"));
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger syncs = new AtomicInteger();
        WatchListSync gated = new WatchListSync(yaciDs, properties) {
            @Override
            public void sync() {
                syncs.incrementAndGet();
                try {
                    release.await(SETTLE.toMillis(), TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                super.sync();
            }
        };
        CountingProcessor processor = new CountingProcessor();
        CompatWorker worker = worker(new IndexBuilder(yaciDs), processor, gated,
                new CheckpointStore(yaciDs, properties.getSchema()), new WorkerLock(yaciDs, properties.getSchema()),
                Duration.ofMillis(100));

        worker.start();

        await().atMost(SETTLE).until(() -> worker.status().state() == WorkerStatus.State.BACKFILLING);
        assertThat(processor.calls.get()).isZero();
        assertThat(checkpointBlock()).isEqualTo(20);

        release.countDown();
        await().atMost(SETTLE).until(() -> worker.status().state() == WorkerStatus.State.CURRENT);
        assertThat(checkpointBlock()).isEqualTo(30);
        assertThat(processor.toBlocks).containsExactly(30L);
        assertThat(gated.needsSync()).isFalse();
        assertThat(jdbc.queryForObject("select data::jsonb -> 'watchList' ->> 'addresses' from store_state", String.class))
                .isEqualTo("[\"addr_test1added\"]");
        // once synced, later iterations do not sync again
        worker.wakeUp();
        await().during(Duration.ofMillis(500)).atMost(Duration.ofSeconds(5))
                .until(() -> worker.status().state() == WorkerStatus.State.CURRENT);
        assertThat(syncs.get()).isEqualTo(1);
    }

    /**
     * yaci rows synced before yaci added tx_index (no backfill) would get NULL ids in the views: the worker advances
     * nothing, retries on its backoff with the remedy in its error, and goes on once yaci's backfill has run.
     */
    @Test
    void waitsForYaciToBackfillNullTxIndexes() {
        addBlocks(1, 20);
        setCursor(20);
        jdbc.update("insert into transaction (tx_hash, block, tx_index, slot, invalid) values (?, 3, null, 30, false)",
                "ab".repeat(32));
        CountingProcessor processor = new CountingProcessor();
        CompatWorker worker = worker(processor, Duration.ofMillis(100));

        worker.start();

        await().atMost(SETTLE).until(() -> worker.status().state() == WorkerStatus.State.RETRYING
                && worker.errorCount() >= 2);
        assertThat(worker.status().lastError()).contains("transaction.tx_index").contains("backfill");
        assertThat(storedLastError()).contains("transaction.tx_index");
        assertThat(processor.calls.get()).isZero();
        assertThat(checkpointBlock()).isZero();

        jdbc.update("update transaction set tx_index = 0 where block = 3"); // yaci's backfill
        await().atMost(SETTLE).until(() -> worker.status().state() == WorkerStatus.State.CURRENT);
        assertThat(checkpointBlock()).isEqualTo(20);
        assertThat(storedLastError()).isNull();
    }

    // ---- helpers ----

    private CompatWorker worker(RangeProcessor processor, Duration idleWait) {
        return worker(new IndexBuilder(yaciDs), processor, idleWait);
    }

    private CompatWorker worker(IndexBuilder indexBuilder, RangeProcessor processor, Duration idleWait) {
        return worker(indexBuilder, processor, new CheckpointStore(yaciDs, properties.getSchema()),
                new WorkerLock(yaciDs, properties.getSchema()), idleWait);
    }

    private CompatWorker worker(IndexBuilder indexBuilder, RangeProcessor processor, CheckpointStore store, WorkerLock lock,
                                Duration idleWait) {
        return worker(indexBuilder, processor, new WatchListSync(yaciDs, properties), store, lock, idleWait);
    }

    private CompatWorker worker(IndexBuilder indexBuilder, RangeProcessor processor, WatchListSync watchListSync,
                                CheckpointStore store, WorkerLock lock, Duration idleWait) {
        CompatWorker worker = new CompatWorker(properties, lock, new SchemaInstaller(yaciDs, properties), indexBuilder,
                new YaciPreconditions(yaciDs), watchListSync, new RollbackHandler(yaciDs, properties), processor,
                store, new CursorReader(yaciDs, 1L));
        worker.setIdleWait(idleWait);
        workers.add(worker);
        return worker;
    }

    private void addBlocks(long from, long to) {
        jdbc.update("insert into block (hash, number, slot, epoch, epoch_slot, block_time, no_of_txs, era) "
                + "select lpad(to_hex(n), 64, '0'), n, n * 10, 0, n * 10, 1000 + n, 0, 6 from generate_series(?::bigint, ?::bigint) n",
                from, to);
    }

    /** yaci keeps a history of cursor rows per event publisher; the newest by slot is the current one. */
    private void setCursor(long block) {
        jdbc.update("delete from cursor_ where block_number > ?", block);
        jdbc.update("insert into cursor_ (id, block_hash, slot, block_number, era) values (1, lpad(to_hex(?::bigint), 64, '0'), ?, ?, 6) "
                + "on conflict do nothing", block, block * 10, block);
        // another publisher's cursor is ignored
        jdbc.update("insert into cursor_ (id, block_hash, slot, block_number, era) values (2, 'other', 999999, 99999, 6) "
                + "on conflict do nothing");
    }

    private long checkpointBlock() {
        List<Long> b = jdbc.queryForList("select block from store_state where state_id = 'dbsync_compat'", Long.class);
        return b.isEmpty() || b.get(0) == null ? 0 : b.get(0);
    }

    private String storedLastError() {
        List<String> e = jdbc.queryForList(
                "select data::jsonb ->> 'lastError' from store_state where state_id = 'dbsync_compat'", String.class);
        return e.isEmpty() ? null : e.get(0);
    }

    /** A yaci-like context: a DataSource transaction manager and transactional event listeners, beans registered
     * by hand (a nested @Configuration here would be picked up by the module's component scan in other tests). */
    private AnnotationConfigApplicationContext yaciContext(CompatWorker worker) {
        AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext();
        ctx.registerBean(PlatformTransactionManager.class, () -> new DataSourceTransactionManager(yaciDs));
        ctx.registerBean(TransactionalEventListenerFactory.class);
        ctx.registerBean(WakeUpListener.class, () -> new WakeUpListener(worker));
        ctx.refresh();
        return ctx;
    }

    /** The real processor, recording each call's toBlock; can be told to fail. */
    private class CountingProcessor extends RangeProcessor {
        final List<Long> toBlocks = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger calls = new AtomicInteger();
        final AtomicBoolean failing = new AtomicBoolean();
        final List<Long> startedAt = Collections.synchronizedList(new ArrayList<>());
        final List<Long> endedAt = Collections.synchronizedList(new ArrayList<>());

        CountingProcessor() {
            super(yaciDs, properties, RangeProcessorPostgresIT.nonceWriter(yaciDs, properties));
        }

        @Override
        public Checkpoint process(Checkpoint from, long toBlock) {
            calls.incrementAndGet();
            if (failing.get()) {
                throw new IllegalStateException("boom");
            }
            toBlocks.add(toBlock);
            startedAt.add(System.nanoTime() / 1_000_000);
            Checkpoint done = super.process(from, toBlock);
            endedAt.add(System.nanoTime() / 1_000_000);
            return done;
        }
    }
}
