package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.ops;

import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker.CompatWorker;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.config.NamingConvention;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DbSyncCompatMetricsTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final CompatWorker worker = mock(CompatWorker.class);
    private final LagProbe probe = mock(LagProbe.class);

    @Test
    void gaugesReadTheProbeAndTheCounterReadsTheWorker() {
        when(probe.read()).thenReturn(LagReading.of(130, 100));
        when(worker.errorCount()).thenReturn(7L);

        new DbSyncCompatMetrics(worker, probe).bindTo(registry);

        assertThat(registry.get(DbSyncCompatMetrics.LAG_BLOCKS).gauge().value()).isEqualTo(30);
        assertThat(registry.get(DbSyncCompatMetrics.CHECKPOINT_BLOCK).gauge().value()).isEqualTo(100);
        assertThat(registry.get(DbSyncCompatMetrics.ERRORS).functionCounter().count()).isEqualTo(7);
    }

    @Test
    void aFailedReadIsNaNNotAnException() {
        when(probe.read()).thenReturn(LagReading.failed("down"));

        new DbSyncCompatMetrics(worker, probe).bindTo(registry);

        assertThat(registry.get(DbSyncCompatMetrics.LAG_BLOCKS).gauge().value()).isNaN();
        assertThat(registry.get(DbSyncCompatMetrics.CHECKPOINT_BLOCK).gauge().value()).isNaN();
    }

    @Test
    void anExceptionInACollaboratorIsNaNNotAnException() {
        when(probe.read()).thenThrow(new IllegalStateException("x"));
        when(worker.errorCount()).thenThrow(new IllegalStateException("x"));

        new DbSyncCompatMetrics(worker, probe).bindTo(registry);

        assertThat(registry.get(DbSyncCompatMetrics.LAG_BLOCKS).gauge().value()).isNaN();
        assertThat(registry.get(DbSyncCompatMetrics.ERRORS).functionCounter().count()).isNaN();
    }

    @Test
    void namesRenderAsTheDocumentedPrometheusNames() {
        new DbSyncCompatMetrics(worker, probe).bindTo(registry);

        // Prometheus renders names in snake case and appends _total to a counter
        assertThat(prometheusName(registry.get(DbSyncCompatMetrics.LAG_BLOCKS).gauge())).isEqualTo("dbsync_compat_lag_blocks");
        assertThat(prometheusName(registry.get(DbSyncCompatMetrics.CHECKPOINT_BLOCK).gauge())).isEqualTo("dbsync_compat_checkpoint_block");
        FunctionCounter errors = registry.get(DbSyncCompatMetrics.ERRORS).functionCounter();
        assertThat(prometheusName(errors) + "_total").isEqualTo("dbsync_compat_errors_total");
        assertThat(registry.getMeters()).extracting(m -> m.getId().getType())
                .containsExactlyInAnyOrder(Meter.Type.GAUGE, Meter.Type.GAUGE, Meter.Type.COUNTER);
    }

    private static String prometheusName(Meter meter) {
        Meter.Id id = meter.getId();
        return NamingConvention.snakeCase.name(id.getName(), id.getType(), id.getBaseUnit());
    }
}
