package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat;

import com.bloxbean.cardano.yaci.store.starter.dbsynccompat.DbSyncCompatAutoConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class DbSyncCompatConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(DbSyncCompatAutoConfiguration.class));

    @Test
    void disabledByDefault_registersNoBeans() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(DbSyncCompatConfiguration.class);
            assertThat(context.getBean(DbSyncCompatProperties.class).isEnabled()).isFalse();
        });
    }

    @Test
    void enabled_bindsProperties() {
        // the enabled module's beans need yaci's DataSource, StoreProperties and GenesisConfig; nothing connects here
        DbSyncCompatWiringPostgresIT.runner(new DriverManagerDataSource("jdbc:postgresql://localhost:1/none"))
                .withPropertyValues(
                        "store.dbsync-compat.enabled=true",
                        "store.dbsync-compat.watch.addresses=addr_test1a,addr_test1b",
                        "store.dbsync-compat.watch.policies=abababababababababababababababababababababababababababab")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(DbSyncCompatConfiguration.class);
                    DbSyncCompatProperties properties = context.getBean(DbSyncCompatProperties.class);
                    assertThat(properties.isEnabled()).isTrue();
                    assertThat(properties.getWatchAddresses()).containsExactly("addr_test1a", "addr_test1b");
                    assertThat(properties.getWatchPolicies()).containsExactly("abababababababababababababababababababababababababababab");
                    assertThat(properties.getSchema()).isEqualTo("cexplorer");
                    assertThat(properties.getWorkerBatchBlocks()).isEqualTo(500);
                    assertThat(properties.getWorkerBatchPause()).isZero();
                    assertThat(properties.getWorkerRetryBackoff()).isEqualTo(Duration.ofSeconds(30));
                    assertThat(properties.getLagAlertBlocks()).isNull();
                });
    }

    @Test
    void bindsTheBatchPause() {
        DbSyncCompatWiringPostgresIT.runner(new DriverManagerDataSource("jdbc:postgresql://localhost:1/none"))
                .withPropertyValues("store.dbsync-compat.enabled=true", "store.dbsync-compat.worker.batch-pause=2s")
                .run(context -> assertThat(context.getBean(DbSyncCompatProperties.class).getWorkerBatchPause())
                        .isEqualTo(Duration.ofSeconds(2)));
    }
}
