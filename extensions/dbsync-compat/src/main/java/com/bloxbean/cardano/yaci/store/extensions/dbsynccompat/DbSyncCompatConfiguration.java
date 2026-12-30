package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat;

import com.bloxbean.cardano.yaci.store.common.config.StoreProperties;
import com.bloxbean.cardano.yaci.store.core.configuration.GenesisConfig;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.nonce.NonceCalculator;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.nonce.NonceWriter;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.nonce.ShelleyGenesisFile;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.ops.DbSyncCompatHealthIndicator;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.ops.DbSyncCompatMetrics;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.ops.LagProbe;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.ops.YaciIndexCheck;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema.IndexBuilder;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema.SchemaInstaller;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema.YaciPreconditions;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker.CheckpointStore;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker.CompatWorker;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker.CursorReader;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker.RangeProcessor;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker.RollbackHandler;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker.WakeUpListener;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker.WatchListSync;
import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker.WorkerLock;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ResourceLoader;

import javax.sql.DataSource;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Master gate of the module: nothing below this package is registered unless store.dbsync-compat.enabled=true.
 *
 * <p>No bean of the module throws on construction, whatever the configuration: validation, the schema install and the
 * Shelley genesis file read all happen in the worker, where a failure is retried and reported in health, so the module
 * can never stop yaci-store from starting.
 *
 * <p>Every collaborator is built on the one {@link DataSource} bean, so {@link NonceWriter}'s statements join
 * {@link RangeProcessor}'s transaction (Spring binds the connection per DataSource instance) and commit or roll back
 * with the batch.
 */
@Configuration
@ConditionalOnProperty(name = "store.dbsync-compat.enabled", havingValue = "true", matchIfMissing = false)
@ComponentScan(basePackages = {"com.bloxbean.cardano.yaci.store.extensions.dbsynccompat"})
public class DbSyncCompatConfiguration {

    /** Creates the configuration; Spring instantiates it. */
    public DbSyncCompatConfiguration() {
        // nothing to initialise: the beans are created by the methods below
    }

    /**
     * Starts the worker once the application context is up, after yaci's own migrations have run. The worker installs
     * the schema itself, so an install failure is retried and shown in health, and never fails the startup.
     */
    @Bean
    ApplicationRunner dbSyncCompatWorkerStarter(CompatWorker worker) {
        return args -> worker.start();
    }

    @Bean
    IndexBuilder dbSyncCompatIndexBuilder(DataSource dataSource) {
        return new IndexBuilder(dataSource);
    }

    /** The Shelley genesis file is read at the first epoch nonce: a network without one fails that batch, not startup. */
    @Bean
    NonceWriter dbSyncCompatNonceWriter(DataSource dataSource, DbSyncCompatProperties properties, GenesisConfig genesis,
                                        StoreProperties storeProperties, ResourceLoader resourceLoader) {
        NonceCalculator calculator = new NonceCalculator(genesis.getSecurityParam(), genesis.getActiveSlotsCoeff(),
                genesis.getEpochLength());
        AtomicReference<byte[]> file = new AtomicReference<>();
        return new NonceWriter(dataSource, properties.getSchema(), calculator, () -> {
            byte[] bytes = file.get();
            if (bytes == null) {
                bytes = ShelleyGenesisFile.read(storeProperties, resourceLoader);
                file.set(bytes);
            }
            return bytes;
        });
    }

    @Bean
    RangeProcessor dbSyncCompatRangeProcessor(DataSource dataSource, DbSyncCompatProperties properties,
                                              NonceWriter nonceWriter) {
        return new RangeProcessor(dataSource, properties, nonceWriter);
    }

    @Bean
    RollbackHandler dbSyncCompatRollbackHandler(DataSource dataSource, DbSyncCompatProperties properties) {
        return new RollbackHandler(dataSource, properties);
    }

    @Bean
    CheckpointStore dbSyncCompatCheckpointStore(DataSource dataSource, DbSyncCompatProperties properties) {
        // the checkpoint lives in yaci's store_state; the schema (checked by the worker) only names recent_block
        return new CheckpointStore(dataSource, properties.getSchema());
    }

    @Bean
    WatchListSync dbSyncCompatWatchListSync(DataSource dataSource, DbSyncCompatProperties properties) {
        return new WatchListSync(dataSource, properties);
    }

    @Bean
    CursorReader dbSyncCompatCursorReader(DataSource dataSource, StoreProperties storeProperties) {
        return new CursorReader(dataSource, storeProperties.getEventPublisherId());
    }

    @Bean
    CompatWorker dbSyncCompatWorker(DataSource dataSource, DbSyncCompatProperties properties, IndexBuilder indexBuilder,
                                    WatchListSync watchListSync, RollbackHandler rollbackHandler,
                                    RangeProcessor rangeProcessor, CheckpointStore checkpointStore, CursorReader cursorReader) {
        return new CompatWorker(properties, new WorkerLock(dataSource, properties.getSchema()),
                new SchemaInstaller(dataSource, properties), indexBuilder, new YaciPreconditions(dataSource), watchListSync,
                rollbackHandler, rangeProcessor, checkpointStore, cursorReader);
    }

    @Bean
    WakeUpListener dbSyncCompatWakeUpListener(CompatWorker worker) {
        return new WakeUpListener(worker);
    }

    @Bean
    LagProbe dbSyncCompatLagProbe(CursorReader cursorReader, CheckpointStore checkpointStore) {
        return new LagProbe(cursorReader, checkpointStore);
    }

    @Bean
    YaciIndexCheck dbSyncCompatYaciIndexCheck(DataSource dataSource) {
        return new YaciIndexCheck(dataSource);
    }

    /** Health contributor {@code dbsyncCompat}. */
    @Bean("dbsyncCompat")
    DbSyncCompatHealthIndicator dbSyncCompatHealthIndicator(CompatWorker worker, LagProbe lagProbe,
                                                            YaciIndexCheck yaciIndexCheck,
                                                            DbSyncCompatProperties properties, GenesisConfig genesis) {
        return new DbSyncCompatHealthIndicator(worker, lagProbe, yaciIndexCheck,
                DbSyncCompatHealthIndicator.lagAlertBlocks(properties.getLagAlertBlocks(), genesis.getSecurityParam()));
    }

    /** A {@code MeterBinder}: Spring Boot's metrics auto-configuration binds it to the application's registries. */
    @Bean
    DbSyncCompatMetrics dbSyncCompatMetrics(CompatWorker worker, LagProbe lagProbe) {
        return new DbSyncCompatMetrics(worker, lagProbe);
    }
}
