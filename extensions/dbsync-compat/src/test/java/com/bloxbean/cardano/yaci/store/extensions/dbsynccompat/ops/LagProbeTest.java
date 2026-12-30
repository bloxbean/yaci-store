package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.ops;

import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker.Checkpoint;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker.CheckpointStore;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker.CursorReader;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;

import java.time.Duration;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LagProbeTest {

    private final CursorReader cursor = mock(CursorReader.class);
    private final CheckpointStore checkpoints = mock(CheckpointStore.class);
    private final AtomicLong nanos = new AtomicLong();
    private final LagProbe probe = new LagProbe(cursor, checkpoints, Duration.ofSeconds(5), nanos::get);

    @Test
    void readsCursorAndCheckpointOncePerCacheWindow() {
        when(cursor.highestBlock()).thenReturn(OptionalLong.of(120));
        when(checkpoints.load()).thenReturn(new Checkpoint(100, 1000, "aa"));

        LagReading first = probe.read();
        nanos.addAndGet(Duration.ofSeconds(4).toNanos());
        LagReading second = probe.read();

        assertThat(first.ok()).isTrue();
        assertThat(first.cursorBlock()).isEqualTo(120);
        assertThat(first.checkpointBlock()).isEqualTo(100);
        assertThat(first.lagBlocks()).isEqualTo(20);
        assertThat(second).isSameAs(first);
        verify(cursor, times(1)).highestBlock();
        verify(checkpoints, times(1)).load();

        nanos.addAndGet(Duration.ofSeconds(2).toNanos());
        when(cursor.highestBlock()).thenReturn(OptionalLong.of(130));
        assertThat(probe.read().lagBlocks()).isEqualTo(30);
        verify(cursor, times(2)).highestBlock();
    }

    @Test
    void noCursorYetIsNoLag() {
        when(cursor.highestBlock()).thenReturn(OptionalLong.empty());
        when(checkpoints.load()).thenReturn(new Checkpoint(0, 0, null));

        LagReading r = probe.read();

        assertThat(r.ok()).isTrue();
        assertThat(r.lagBlocks()).isZero();
    }

    @Test
    void checkpointAboveCursorIsNoLag() {
        // a yaci rollback the worker has not handled yet
        when(cursor.highestBlock()).thenReturn(OptionalLong.of(90));
        when(checkpoints.load()).thenReturn(new Checkpoint(100, 1000, "aa"));

        assertThat(probe.read().lagBlocks()).isZero();
    }

    @Test
    void aFailedReadIsReportedAndCachedNeverThrown() {
        when(cursor.highestBlock()).thenThrow(new DataAccessResourceFailureException("connection refused"));

        LagReading r = probe.read();
        LagReading again = probe.read();

        assertThat(r.ok()).isFalse();
        assertThat(r.error()).contains("connection refused");
        assertThat(again).isSameAs(r);
        verify(cursor, times(1)).highestBlock();
    }

    @Test
    void anErrorIsReportedToo() {
        when(cursor.highestBlock()).thenThrow(new StackOverflowError("deep"));

        assertThat(probe.read().ok()).isFalse();
    }
}
