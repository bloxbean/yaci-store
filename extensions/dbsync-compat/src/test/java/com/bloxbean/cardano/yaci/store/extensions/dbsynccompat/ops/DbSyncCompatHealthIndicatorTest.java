package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.ops;

import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema.IndexBuilder;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker.CompatWorker;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker.WorkerStatus;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker.WorkerStatus.State;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DbSyncCompatHealthIndicatorTest {

    private static final long THRESHOLD = 216;

    private final CompatWorker worker = mock(CompatWorker.class);
    private final LagProbe probe = mock(LagProbe.class);
    private final YaciIndexCheck yaciIndexes = mock(YaciIndexCheck.class);
    private final DbSyncCompatHealthIndicator indicator =
            new DbSyncCompatHealthIndicator(worker, probe, yaciIndexes, THRESHOLD);

    @BeforeEach
    void yaciIndexesPresent() {
        when(yaciIndexes.read()).thenReturn(new YaciIndexCheck.Reading(YaciIndexCheck.IndexState.PRESENT, List.of()));
    }

    private void given(State state, long checkpoint, long cursor, String lastError) {
        when(worker.status()).thenReturn(new WorkerStatus(state, checkpoint, Math.max(0, cursor - checkpoint), lastError));
        when(probe.read()).thenReturn(LagReading.of(cursor, checkpoint));
    }

    @Test
    void currentWithinThresholdIsUp() {
        given(State.CURRENT, 1000, 1001, null);

        Health h = indicator.health();

        assertThat(h.getStatus()).isEqualTo(Status.UP);
        assertThat(h.getDetails())
                .containsEntry("state", "CURRENT")
                .containsEntry("role", "active")
                .containsEntry("checkpointBlock", 1000L)
                .containsEntry("cursorBlock", 1001L)
                .containsEntry("lagBlocks", 1L)
                .containsEntry("lagAlertBlocks", THRESHOLD)
                .doesNotContainKey("lastError");
    }

    /**
     * Missing statistics of the cx_* expression indexes are a warning in the details, never a degraded status: the
     * consumer's plans do not depend on them (it runs with enable_incremental_sort off).
     */
    @Test
    void missingExpressionStatisticsAreAWarningNotADegradedStatus() {
        given(State.CURRENT, 1000, 1001, null);
        when(worker.statisticsState()).thenReturn(IndexBuilder.StatisticsState.NOT_OWNER);
        when(worker.statisticsDetail()).thenReturn("not the owner of transaction");

        Health h = indicator.health();

        assertThat(h.getStatus()).isEqualTo(Status.UP);
        assertThat(h.getDetails()).containsEntry("expressionStatistics", "NOT_OWNER")
                .containsEntry("expressionStatisticsWarning", "not the owner of transaction");
    }

    @Test
    void presentExpressionStatisticsCarryNoWarning() {
        given(State.CURRENT, 1000, 1001, null);
        when(worker.statisticsState()).thenReturn(IndexBuilder.StatisticsState.PRESENT);

        Health h = indicator.health();

        assertThat(h.getStatus()).isEqualTo(Status.UP);
        assertThat(h.getDetails()).containsEntry("expressionStatistics", "PRESENT")
                .doesNotContainKey("expressionStatisticsWarning");
    }

    @Test
    void currentAtOrOverThresholdIsDegraded() {
        given(State.CURRENT, 1000, 1000 + THRESHOLD, null);

        Health h = indicator.health();

        assertThat(h.getStatus()).isEqualTo(DbSyncCompatHealthIndicator.DEGRADED);
        assertThat(h.getDetails()).containsEntry("lagBlocks", THRESHOLD);
        assertThat((String) h.getDetails().get("reason")).contains("lag");
    }

    @ParameterizedTest
    @EnumSource(value = State.class, names = {"BUILDING_INDEXES", "BACKFILLING", "CATCHING_UP", "RETRYING"})
    void workingOrRetryingStatesAreDegraded(State state) {
        given(state, 1000, 1000, state == State.RETRYING ? "java.lang.IllegalStateException: boom" : null);

        Health h = indicator.health();

        assertThat(h.getStatus()).isEqualTo(DbSyncCompatHealthIndicator.DEGRADED);
        assertThat(h.getDetails()).containsEntry("state", state.name()).containsEntry("role", "active");
        if (state == State.RETRYING) {
            assertThat(h.getDetails()).containsEntry("lastError", "java.lang.IllegalStateException: boom");
            // the reason says why, not only that it retries
            assertThat((String) h.getDetails().get("reason")).contains("RETRYING").contains("boom");
        }
    }

    @Test
    void standbyIsUpWithItsRole() {
        // the passive instance reports the active instance's checkpoint; a lag there is the active one's to report
        given(State.STANDBY, 1000, 1000 + 10 * THRESHOLD, "another instance holds the dbsync-compat worker lock");

        Health h = indicator.health();

        assertThat(h.getStatus()).isEqualTo(Status.UP);
        assertThat(h.getDetails()).containsEntry("state", "STANDBY").containsEntry("role", "standby");
    }

    @Test
    void missingYaciIndexesAreDegradedWithAClearReason() {
        given(State.CURRENT, 1000, 1000, null);
        when(yaciIndexes.read()).thenReturn(new YaciIndexCheck.Reading(YaciIndexCheck.IndexState.MISSING,
                List.of("idx_address_utxo_owner_addr", "idx_transaction_block")));

        Health h = indicator.health();

        assertThat(h.getStatus()).isEqualTo(DbSyncCompatHealthIndicator.DEGRADED);
        assertThat((String) h.getDetails().get("reason"))
                .contains("idx_address_utxo_owner_addr, idx_transaction_block")
                .contains("create-index.sql");
        assertThat(h.getDetails()).containsEntry("yaciIndexes", "MISSING")
                .containsEntry("missingYaciIndexes", List.of("idx_address_utxo_owner_addr", "idx_transaction_block"));
    }

    @Test
    void unknownYaciIndexesDoNotDegradeByThemselves() {
        given(State.CURRENT, 1000, 1000, null);
        when(yaciIndexes.read()).thenReturn(new YaciIndexCheck.Reading(YaciIndexCheck.IndexState.UNKNOWN, List.of()));

        assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);
    }

    @Test
    void lagReadFailureIsDegradedNotDown() {
        when(worker.status()).thenReturn(new WorkerStatus(State.CURRENT, 1000, 0, null));
        when(probe.read()).thenReturn(LagReading.failed("connection refused"));

        Health h = indicator.health();

        assertThat(h.getStatus()).isEqualTo(DbSyncCompatHealthIndicator.DEGRADED);
        assertThat(h.getDetails()).containsEntry("lagError", "connection refused");
    }

    @Test
    void anExceptionInsideTheIndicatorIsReportedNotThrown() {
        when(worker.status()).thenThrow(new IllegalStateException("broken"));

        Health h = indicator.health();

        assertThat(h.getStatus()).isEqualTo(DbSyncCompatHealthIndicator.DEGRADED);
        assertThat((String) h.getDetails().get("error")).contains("broken");
    }

    @Test
    void noInputYieldsDown() {
        for (State state : State.values()) {
            for (long lag : new long[]{0, THRESHOLD - 1, THRESHOLD, 100 * THRESHOLD}) {
                for (YaciIndexCheck.IndexState index : YaciIndexCheck.IndexState.values()) {
                    for (boolean readFails : new boolean[]{false, true}) {
                        when(worker.status()).thenReturn(new WorkerStatus(state, 5, lag, readFails ? "x" : null));
                        when(probe.read()).thenReturn(readFails ? LagReading.failed("x") : LagReading.of(5 + lag, 5));
                        when(yaciIndexes.read()).thenReturn(new YaciIndexCheck.Reading(index,
                                index == YaciIndexCheck.IndexState.MISSING ? YaciIndexCheck.INDEXES : List.of()));

                        Status status = indicator.health().getStatus();

                        assertThat(status).as("%s lag %d index %s readFails %s", state, lag, index, readFails)
                                .isNotEqualTo(Status.DOWN).isNotEqualTo(Status.OUT_OF_SERVICE);
                    }
                }
            }
        }
        when(worker.status()).thenReturn(null);
        when(probe.read()).thenThrow(new RuntimeException("x"));
        when(yaciIndexes.read()).thenThrow(new RuntimeException("x"));
        assertThat(indicator.health().getStatus()).isEqualTo(DbSyncCompatHealthIndicator.DEGRADED);
    }

    @Test
    void thresholdIsHalfTheSecurityParameterUnlessConfigured() {
        assertThat(DbSyncCompatHealthIndicator.lagAlertBlocks(null, 432)).isEqualTo(216);
        assertThat(DbSyncCompatHealthIndicator.lagAlertBlocks(null, 2160)).isEqualTo(1080);
        assertThat(DbSyncCompatHealthIndicator.lagAlertBlocks(50, 432)).isEqualTo(50);
        // a non-positive setting would make health permanently degraded: treated as unset
        assertThat(DbSyncCompatHealthIndicator.lagAlertBlocks(0, 432)).isEqualTo(216);
        // a genesis without k must not give a threshold of 0
        assertThat(DbSyncCompatHealthIndicator.lagAlertBlocks(null, 0)).isEqualTo(1);
    }
}
