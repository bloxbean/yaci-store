package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.ops;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.health.actuate.endpoint.SimpleStatusAggregator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.core.io.support.SpringFactoriesLoader;
import org.springframework.mock.env.MockEnvironment;

import java.util.Arrays;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class HealthStatusOrderDefaultsTest {

    private static final String ORDER = HealthStatusOrderDefaults.ORDER_PROPERTY;

    private final HealthStatusOrderDefaults processor = new HealthStatusOrderDefaults();

    @Test
    void enabledModuleRegistersDegradedBelowUp() {
        MockEnvironment env = new MockEnvironment().withProperty("store.dbsync-compat.enabled", "true");

        processor.postProcessEnvironment(env, new SpringApplication());

        assertThat(env.getProperty(ORDER)).isEqualTo("DOWN,OUT_OF_SERVICE,UP,DEGRADED,UNKNOWN");
        // with that order, a DEGRADED component leaves the aggregate UP, so readiness does not fail
        SimpleStatusAggregator aggregator = new SimpleStatusAggregator(Arrays.asList(env.getProperty(ORDER).split(",")));
        assertThat(aggregator.getAggregateStatus(Set.of(Status.UP, DbSyncCompatHealthIndicator.DEGRADED)))
                .isEqualTo(Status.UP);
        assertThat(aggregator.getAggregateStatus(Set.of(DbSyncCompatHealthIndicator.DEGRADED)))
                .isEqualTo(DbSyncCompatHealthIndicator.DEGRADED);
        assertThat(aggregator.getAggregateStatus(Set.of(Status.DOWN, DbSyncCompatHealthIndicator.DEGRADED)))
                .isEqualTo(Status.DOWN);
    }

    @Test
    void anOrderTheApplicationSetsIsKept() {
        MockEnvironment env = new MockEnvironment().withProperty("store.dbsync-compat.enabled", "true")
                .withProperty(ORDER, "DOWN,UP");

        processor.postProcessEnvironment(env, new SpringApplication());

        assertThat(env.getProperty(ORDER)).isEqualTo("DOWN,UP");
    }

    @Test
    void disabledModuleChangesNothing() {
        MockEnvironment env = new MockEnvironment();

        processor.postProcessEnvironment(env, new SpringApplication());

        assertThat(env.getProperty(ORDER)).isNull();
    }

    @Test
    void isRegisteredAsAnEnvironmentPostProcessor() {
        assertThat(SpringFactoriesLoader.loadFactoryNames(org.springframework.boot.EnvironmentPostProcessor.class,
                getClass().getClassLoader())).contains(HealthStatusOrderDefaults.class.getName());
    }
}
