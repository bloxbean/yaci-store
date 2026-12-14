package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;

/** Master gate of the module: nothing below this package is registered unless store.dbsync-compat.enabled=true. */
@Configuration
@ConditionalOnProperty(name = "store.dbsync-compat.enabled", havingValue = "true", matchIfMissing = false)
@ComponentScan(basePackages = {"com.bloxbean.cardano.yaci.store.extensions.dbsynccompat"})
public class DbSyncCompatConfiguration {
}
