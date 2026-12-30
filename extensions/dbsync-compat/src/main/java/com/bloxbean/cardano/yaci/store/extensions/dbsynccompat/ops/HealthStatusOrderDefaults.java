package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.ops;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.Map;

/**
 * Registers the {@link DbSyncCompatHealthIndicator#DEGRADED} status in the health aggregator's order, below
 * {@code UP}: a degraded extension then leaves the overall status {@code UP} (HTTP 200), so it never fails yaci-store's
 * readiness, while {@code dbsyncCompat} itself still shows {@code DEGRADED}. Without an entry, Spring Boot leaves an
 * unknown status out of the aggregate altogether.
 *
 * <p>Only when the module is enabled, and only as a default: an order the application sets itself is kept, and it
 * must then list {@code DEGRADED} itself.
 */
public class HealthStatusOrderDefaults implements EnvironmentPostProcessor, Ordered {

    static final String ORDER_PROPERTY = "management.endpoint.health.status.order";
    static final String DEFAULT_ORDER = "DOWN,OUT_OF_SERVICE,UP,DEGRADED,UNKNOWN";
    private static final String SOURCE_NAME = "dbsyncCompatHealthStatusOrder";

    /** Creates the post-processor; Spring Boot instantiates it from {@code spring.factories}. */
    public HealthStatusOrderDefaults() {
        // nothing to initialise: the class keeps no state
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        if (!"true".equalsIgnoreCase(environment.getProperty("store.dbsync-compat.enabled"))
                || environment.containsProperty(ORDER_PROPERTY)) {
            return;
        }
        environment.getPropertySources().addLast(new MapPropertySource(SOURCE_NAME, Map.of(ORDER_PROPERTY, DEFAULT_ORDER)));
    }

    /** After the config data (application.properties, profiles) is loaded, so the application's own setting is seen. */
    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}
