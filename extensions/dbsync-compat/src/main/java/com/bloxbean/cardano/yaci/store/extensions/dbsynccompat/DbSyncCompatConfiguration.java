package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat;

import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema.SchemaInstaller;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;

/** Master gate of the module: nothing below this package is registered unless store.dbsync-compat.enabled=true. */
@Configuration
@ConditionalOnProperty(name = "store.dbsync-compat.enabled", havingValue = "true", matchIfMissing = false)
@ComponentScan(basePackages = {"com.bloxbean.cardano.yaci.store.extensions.dbsynccompat"})
public class DbSyncCompatConfiguration {

    /** Installs the schema once the application context is up, after yaci's own migrations have run. */
    @Bean
    ApplicationRunner dbSyncCompatSchemaInstaller(ObjectProvider<DataSource> dataSource, DbSyncCompatProperties properties) {
        return args -> new SchemaInstaller(dataSource.getObject(), properties).install();
    }
}
