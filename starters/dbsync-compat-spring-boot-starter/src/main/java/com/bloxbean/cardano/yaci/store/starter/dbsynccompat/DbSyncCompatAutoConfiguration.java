package com.bloxbean.cardano.yaci.store.starter.dbsynccompat;

import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.DbSyncCompatConfiguration;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.DbSyncCompatProperties;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

/** Spring Boot auto-configuration of the dbsync-compat extension: binds {@code store.dbsync-compat.*} and imports the module. */
@AutoConfiguration
@EnableConfigurationProperties(DbSyncCompatStarterProperties.class)
@Import({DbSyncCompatConfiguration.class})
public class DbSyncCompatAutoConfiguration {

    /** Creates the auto-configuration; Spring instantiates it. */
    public DbSyncCompatAutoConfiguration() {
        // nothing to initialise: the beans are created by the methods below
    }

    /**
     * Copies the bound {@code store.dbsync-compat.*} values into the extension's properties object, unless the
     * application defines its own {@link DbSyncCompatProperties} bean.
     *
     * @param source the bound configuration properties
     * @return the extension's properties
     */
    @Bean
    @ConditionalOnMissingBean
    public DbSyncCompatProperties dbSyncCompatProperties(DbSyncCompatStarterProperties source) {
        DbSyncCompatProperties properties = new DbSyncCompatProperties();
        properties.setEnabled(source.isEnabled());
        properties.setSchema(source.getSchema());
        properties.setWatchAddresses(source.getWatch().getAddresses());
        properties.setWatchPolicies(source.getWatch().getPolicies());
        properties.setNameHolderIndexes(source.getNameHolderIndexes());
        properties.setWorkerBatchBlocks(source.getWorker().getBatchBlocks());
        properties.setWorkerBatchPause(source.getWorker().getBatchPause());
        properties.setWorkerRetryBackoff(source.getWorker().getRetryBackoff());
        properties.setLagAlertBlocks(source.getLag().getAlertBlocks());
        return properties;
    }
}
