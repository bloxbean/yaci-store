package com.bloxbean.cardano.yaci.store.starter.dbsynccompat;

import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.DbSyncCompatConfiguration;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.DbSyncCompatProperties;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

@AutoConfiguration
@EnableConfigurationProperties(DbSyncCompatStarterProperties.class)
@Import({DbSyncCompatConfiguration.class})
public class DbSyncCompatAutoConfiguration {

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
        properties.setWorkerRetryBackoff(source.getWorker().getRetryBackoff());
        properties.setLagAlertBlocks(source.getLag().getAlertBlocks());
        return properties;
    }
}
