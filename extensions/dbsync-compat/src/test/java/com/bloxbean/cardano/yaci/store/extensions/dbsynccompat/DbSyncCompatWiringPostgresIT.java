package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat;

import com.bloxbean.cardano.yaci.store.common.config.StoreProperties;
import com.bloxbean.cardano.yaci.store.core.configuration.GenesisConfig;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.nonce.NonceWriter;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.nonce.PreviewNonceFixture;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.ops.DbSyncCompatHealthIndicator;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.ops.DbSyncCompatMetrics;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.ops.LagProbe;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.ops.YaciIndexCheck;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema.IndexBuilder;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema.SchemaInstaller;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker.Checkpoint;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker.CheckpointStore;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker.CompatWorker;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker.CursorReader;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker.RangeProcessor;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker.RollbackHandler;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker.WakeUpListener;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker.WatchListSync;
import com.bloxbean.cardano.yaci.store.starter.dbsynccompat.DbSyncCompatAutoConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.health.contributor.Health;
import org.springframework.context.ApplicationContext;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.micrometer.metrics.autoconfigure.MetricsAutoConfiguration;
import org.springframework.boot.micrometer.metrics.autoconfigure.export.simple.SimpleMetricsExportAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;
import java.sql.Connection;
import java.time.Duration;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The module's beans as the starter wires them, on one DataSource. */
@Testcontainers(disabledWithoutDocker = true)
class DbSyncCompatWiringPostgresIT {

    private static final String YACI_SCHEMA = "yaci_store";

    @Container
    static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16");

    private DriverManagerDataSource yaciDs;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() throws Exception {
        JdbcTemplate admin = new JdbcTemplate(new DriverManagerDataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword()));
        admin.execute("drop schema if exists cexplorer cascade");
        admin.execute("drop schema if exists " + YACI_SCHEMA + " cascade");
        admin.execute("create schema " + YACI_SCHEMA);
        String sep = PG.getJdbcUrl().contains("?") ? "&" : "?";
        yaciDs = new DriverManagerDataSource(PG.getJdbcUrl() + sep + "currentSchema=" + YACI_SCHEMA,
                PG.getUsername(), PG.getPassword());
        try (Connection c = yaciDs.getConnection()) {
            ScriptUtils.executeSqlScript(c, new ClassPathResource("yaci-tables.sql"));
        }
        new SchemaInstaller(yaciDs, new DbSyncCompatProperties()).install();
        try (Connection c = yaciDs.getConnection()) {
            ScriptUtils.executeSqlScript(c, new ClassPathResource("seed-chain.sql"));
        }
        jdbc = new JdbcTemplate(yaciDs);
    }

    static ApplicationContextRunner runner(DataSource dataSource) {
        return runner(dataSource, p -> {
        });
    }

    static ApplicationContextRunner runner(DataSource dataSource, Consumer<StoreProperties> customizer) {
        StoreProperties storeProperties = new StoreProperties();
        storeProperties.setProtocolMagic(2);
        storeProperties.setEventPublisherId(1L);
        customizer.accept(storeProperties);
        GenesisConfig genesis = mock(GenesisConfig.class);
        when(genesis.getSecurityParam()).thenReturn(PreviewNonceFixture.SECURITY_PARAM);
        when(genesis.getActiveSlotsCoeff()).thenReturn(PreviewNonceFixture.ACTIVE_SLOTS_COEFF);
        when(genesis.getEpochLength()).thenReturn(PreviewNonceFixture.EPOCH_LENGTH);
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(DbSyncCompatAutoConfiguration.class))
                .withBean(DataSource.class, () -> dataSource)
                .withBean(StoreProperties.class, () -> storeProperties)
                .withBean(GenesisConfig.class, () -> genesis)
                .withPropertyValues("store.dbsync-compat.enabled=true");
    }

    @Test
    void registersEveryCollaborator() {
        runner(yaciDs).run(context -> {
            assertThat(context).hasNotFailed();
            for (Class<?> type : new Class<?>[]{IndexBuilder.class, NonceWriter.class, RangeProcessor.class,
                    RollbackHandler.class, CheckpointStore.class, WatchListSync.class, CursorReader.class,
                    CompatWorker.class, WakeUpListener.class, LagProbe.class, YaciIndexCheck.class,
                    DbSyncCompatHealthIndicator.class, DbSyncCompatMetrics.class}) {
                assertThat(context).hasSingleBean(type);
            }
            // the actuator names the contributor after the bean
            assertThat(context.getBean("dbsyncCompat")).isInstanceOf(HealthIndicator.class);
            // started by the module's ApplicationRunner, not by the context refresh
            assertThat(context.getBean(CompatWorker.class).isRunning()).isFalse();
        });
    }

    /** Health and meters through the wired beans: preview's k = 432 gives a lag threshold of 216. */
    @Test
    void healthAndMetersThroughTheWiredBeans() {
        jdbc.update("insert into cursor_ (id, block_number, slot, block_hash) values (1, 20, 200, 'aa')");
        // the binder is applied by Spring Boot's metrics auto-configuration, as in an application
        runner(yaciDs).withConfiguration(AutoConfigurations.of(MetricsAutoConfiguration.class,
                SimpleMetricsExportAutoConfiguration.class)).run(context -> {
            HealthIndicator health = context.getBean("dbsyncCompat", HealthIndicator.class);
            var h = health.health();
            assertThat(h.getStatus()).isEqualTo(DbSyncCompatHealthIndicator.DEGRADED); // worker not started, no create-index.sql indexes
            assertThat(h.getDetails()).containsEntry("lagAlertBlocks", 216L)
                    .containsEntry("cursorBlock", 20L).containsEntry("checkpointBlock", 0L).containsEntry("lagBlocks", 20L);
            assertThat((String) h.getDetails().get("reason")).contains("idx_address_utxo_owner_addr")
                    .contains("idx_transaction_block").contains("idx_txn_metadata_tx_hash");

            MeterRegistry meters = context.getBean(MeterRegistry.class);
            assertThat(meters.get(DbSyncCompatMetrics.LAG_BLOCKS).gauge().value()).isEqualTo(20);
            assertThat(meters.get(DbSyncCompatMetrics.CHECKPOINT_BLOCK).gauge().value()).isEqualTo(0);
            assertThat(meters.get(DbSyncCompatMetrics.ERRORS).functionCounter().count()).isEqualTo(0);
        });
    }

    /**
     * Nothing of the module may fail yaci's startup: a schema install that fails (here a foreign table in the schema,
     * which Flyway refuses to migrate over) leaves the context up, the starter runner returns, and the worker retries
     * with the reason in health.
     */
    @Test
    void installFailureDoesNotStopTheApplication() {
        jdbc.execute("drop schema cexplorer cascade");
        jdbc.execute("create schema cexplorer");
        jdbc.execute("create table cexplorer.tx_out (x integer)"); // not ours: Flyway will not install over it
        jdbc.update("insert into cursor_ (id, block_number, slot, block_hash) values (1, 20, 200, 'aa')");

        runner(yaciDs).withPropertyValues("store.dbsync-compat.worker.retry-backoff=100ms").run(context -> {
            assertThat(context).hasNotFailed();
            startWorker(context);

            await().atMost(Duration.ofSeconds(60)).until(() -> reason(context).contains("Flyway"));
            assertThat(context.getBean(CompatWorker.class).status().lastError()).contains("cexplorer");
            assertThat(context.getBean(CompatWorker.class).isRunning()).isTrue();

            // the operator removes the obstacle: the next retry installs the schema and the worker catches up
            jdbc.execute("drop table cexplorer.tx_out");
            await().atMost(Duration.ofSeconds(60)).until(() -> "CURRENT".equals(health(context).getDetails().get("state")));
            assertThat(jdbc.queryForObject("select block from store_state where state_id = 'dbsync_compat'", Long.class))
                    .isEqualTo(20L);
        });
    }

    /** Invalid configuration fails no bean: the context starts and health names the offending value. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "store.dbsync-compat.schema=Bad-Schema                  | Bad-Schema",
            "store.dbsync-compat.watch.policies=not-a-policy        | not-a-policy",
            "store.dbsync-compat.name-holder-indexes=bad index name | bad index name"})
    void invalidConfigurationDoesNotStopTheApplication(String property, String offending) {
        runner(yaciDs).withPropertyValues(property, "store.dbsync-compat.worker.retry-backoff=100ms").run(context -> {
            assertThat(context).hasNotFailed();
            startWorker(context);

            await().atMost(Duration.ofSeconds(60)).until(() -> reason(context).contains(offending));
            assertThat(context.getBean(CompatWorker.class).status().lastError()).contains(offending);
            assertThat(context.getBean(CompatWorker.class).isRunning()).isTrue();
        });
    }

    /**
     * A network yaci bundles no Shelley genesis file for, without store.cardano.shelley-genesis-file: the context
     * starts and only the batch that needs the genesis nonce fails, with the reason in health.
     */
    @Test
    void unmappedNetworkFailsOnlyTheNonceBatch() {
        jdbc.update("insert into cursor_ (id, block_number, slot, block_hash) values (1, 20, 200, 'aa')");

        runner(yaciDs, p -> p.setProtocolMagic(42)).withPropertyValues("store.dbsync-compat.worker.retry-backoff=100ms")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    startWorker(context);

                    await().atMost(Duration.ofSeconds(60))
                            .until(() -> reason(context).contains("store.cardano.shelley-genesis-file"));
                    assertThat(context.getBean(CompatWorker.class).status().lastError()).contains("protocol magic 42");
                });
    }

    private static void startWorker(ApplicationContext context) throws Exception {
        ApplicationArguments args = new DefaultApplicationArguments();
        for (ApplicationRunner r : context.getBeansOfType(ApplicationRunner.class).values()) {
            r.run(args); // what SpringApplication.run does after the refresh; a throw here would fail yaci's startup
        }
    }

    private static Health health(ApplicationContext context) {
        return (Health) context.getBean("dbsyncCompat", HealthIndicator.class).health();
    }

    private static String reason(ApplicationContext context) {
        Object reason = health(context).getDetails().get("reason");
        return reason == null ? "" : reason.toString();
    }

    /** The wired NonceWriter writes on RangeProcessor's transaction: its failure leaves nothing of the batch. */
    @Test
    void nonceFailureRollsBackTheBatchThroughTheWiredBeans() {
        // a TPraos epoch 1 from block 15, whose extra entropy row yaci has not written: epoch 0's row is written first
        jdbc.update("update block set era = 5");
        jdbc.update("update block set epoch = 1, epoch_slot = slot - 150 where number >= 15");

        runner(yaciDs).run(context -> {
            RangeProcessor processor = context.getBean(RangeProcessor.class);
            assertThatThrownBy(() -> processor.process(new Checkpoint(0, 0, null), 20))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("epoch 1");
            assertThat(jdbc.queryForObject("select count(*) from cexplorer.epoch_nonce", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("select count(*) from cexplorer.multi_asset", Integer.class)).isZero();
            assertThat(jdbc.queryForObject("select count(*) from store_state", Integer.class)).isZero();

            jdbc.update("insert into epoch_param (epoch, params) values (1, '{\"extra_entropy\":\"0,\"}'::jsonb)");
            assertThat(processor.process(new Checkpoint(0, 0, null), 20).block()).isEqualTo(20);
            assertThat(jdbc.queryForList("select epoch from cexplorer.epoch_nonce order by epoch", Integer.class))
                    .containsExactly(0, 1);
        });
    }
}
