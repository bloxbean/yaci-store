package com.bloxbean.cardano.yaci.store.starter.core;

import com.bloxbean.cardano.yaci.core.config.YaciConfig;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import com.bloxbean.cardano.yaci.helper.*;
import com.bloxbean.cardano.yaci.store.client.epoch.DummyEpochNonceClient;
import com.bloxbean.cardano.yaci.store.client.epoch.EpochNonceClient;
import com.bloxbean.cardano.yaci.store.client.governance.DummyProposalStateClientImpl;
import com.bloxbean.cardano.yaci.store.client.governance.ProposalStateClient;
import com.bloxbean.cardano.yaci.store.client.staking.DummyStakingClient;
import com.bloxbean.cardano.yaci.store.client.staking.StakingClient;
import com.bloxbean.cardano.yaci.store.client.utxo.DummyUtxoClient;
import com.bloxbean.cardano.yaci.store.client.utxo.UtxoClient;
import com.bloxbean.cardano.yaci.store.client.utxo.UtxoClientImpl;
import com.bloxbean.cardano.yaci.store.common.executor.ParallelExecutor;
import com.bloxbean.cardano.yaci.store.common.util.Jackson2RestTemplate;
import com.bloxbean.cardano.yaci.store.core.StoreConfiguration;
import com.bloxbean.cardano.yaci.store.common.config.StoreProperties;
import com.bloxbean.cardano.yaci.store.core.annotation.ReadOnly;
import com.bloxbean.cardano.yaci.store.core.service.ApplicationStartListener;
import com.bloxbean.cardano.yaci.store.core.service.BlockFinder;
import com.bloxbean.cardano.yaci.store.core.service.local.LocalClientProviderPoolObjectFactory;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.pool2.impl.GenericObjectPool;
import org.apache.commons.pool2.impl.GenericObjectPoolConfig;
import org.jooq.conf.RenderQuotedNames;
import org.jooq.impl.DefaultConfiguration;
import org.jooq.jpa.extensions.DefaultAnnotatedPojoMemberProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.boot.jooq.autoconfigure.DefaultConfigurationCustomizer;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;

@AutoConfiguration
@EnableConfigurationProperties(YaciStoreProperties.class)
@ComponentScan(basePackages = {"com.bloxbean.cardano.yaci.store.common", "com.bloxbean.cardano.yaci.store.events"})
@EnableJpaRepositories( basePackages = {"com.bloxbean.cardano.yaci.store.common", "com.bloxbean.cardano.yaci.store.events"})
@EntityScan(basePackages = {"com.bloxbean.cardano.yaci.store.common", "com.bloxbean.cardano.yaci.store.events"})
@EnableTransactionManagement
@EnableScheduling
@Import(StoreConfiguration.class)
@Slf4j
public class YaciStoreAutoConfiguration {
    @Autowired
    YaciStoreProperties properties;

    static {
        System.setProperty("org.jooq.no-logo", "true");
        System.setProperty("org.jooq.no-tips", "true");
    }

    @PostConstruct
    public void configureYaciConfig() {
        YaciConfig yaciConfig = YaciConfig.INSTANCE;

        boolean returnTxBodyCbor = properties.getCardano().isReturnTxBodyCbor();
        boolean returnBlockCbor = properties.getCardano().isReturnBlockCbor();

        yaciConfig.setReturnTxBodyCbor(returnTxBodyCbor);
        yaciConfig.setReturnBlockCbor(returnBlockCbor);
    }

    @Bean
    @ReadOnly(false)
    @Scope("prototype")
    public BlockRangeSync blockRangeSync() {
        log.info("Creating BlockRangeSync to fetch blocks");
        BlockRangeSync blockRangeSync = new BlockRangeSync(properties.getCardano().getHost(), properties.getCardano().getPort(), properties.getCardano().getProtocolMagic());
        return blockRangeSync;
    }

    @Bean
    @ReadOnly(false)
    public BlockSync blockSync() {
        BlockSync blockSync = new BlockSync(properties.getCardano().getHost(), properties.getCardano().getPort(), properties.getCardano().getProtocolMagic(), Point.ORIGIN);
        return blockSync;
    }

    @Bean
    @ReadOnly(false)
    public GenesisBlockFinder genesisBlockFinder() {
        GenesisBlockFinder genesisBlockFinder = new GenesisBlockFinder(properties.getCardano().getHost(), properties.getCardano().getPort(), properties.getCardano().getProtocolMagic());
        return genesisBlockFinder;
    }

    @Bean
    @ReadOnly(false)
    public BlockFinder blockFinder(BlockSync blockSync) {
        BlockFinder blockFinder = new BlockFinder(blockSync);
        return blockFinder;
    }

    @Bean(name = "localClientProviderPool")
    public GenericObjectPool<LocalClientProvider> localClientProviderPoolSocketPath(Environment env) {
        String n2cSocketPath = env.getProperty("store.cardano.n2c-node-socket-path");
        String n2cHost = env.getProperty("store.cardano.n2c-host");
        LocalClientProviderPoolObjectFactory factory = null;

        GenericObjectPoolConfig<LocalClientProvider> config = new GenericObjectPoolConfig<>();
        config.setMaxTotal(properties.getCardano().getN2cPoolMaxTotal());
        config.setMinIdle(properties.getCardano().getN2cPoolMinIdle());
        config.setMaxIdle(properties.getCardano().getN2cPoolMaxIdle());
        config.setMaxWait(Duration.ofMillis(properties.getCardano().getN2cPoolMaxWaitInMillis()));
        config.setJmxEnabled(false);

        if (n2cSocketPath != null && !n2cSocketPath.isEmpty()) {
            factory = new LocalClientProviderPoolObjectFactory(
                    properties.getCardano().getN2cNodeSocketPath(),
                    properties.getCardano().getProtocolMagic());
        } else if (n2cHost != null && !n2cHost.isEmpty()) {
            factory = new LocalClientProviderPoolObjectFactory(
                    properties.getCardano().getN2cHost(),
                    properties.getCardano().getN2cPort(),
                    properties.getCardano().getProtocolMagic());
        }
        return factory != null ? new GenericObjectPool<>(factory, config) : null;
    }

    @Bean
    @ConditionalOnBean(name = {"localClientProvider"})
    public ApplicationStartListener applicationStartListener(LocalClientProvider localClientProvider) {
        log.info("ApplicationStartListener with LocalClientProvider created >>");
        return new ApplicationStartListener(localClientProvider);
    }

    @Bean
    @ConditionalOnMissingBean(name = "utxoClient")
    public UtxoClient utxoClient(RestTemplate restTemplate) {
        if (properties.getUtxoClientUrl() != null && !properties.getUtxoClientUrl().isEmpty())
            return new UtxoClientImpl(restTemplate, properties.getUtxoClientUrl().trim());
        else
            return new DummyUtxoClient();
    }

    @Bean
    @ConditionalOnMissingBean(name = "stakingClient")
    public StakingClient stakingClient() {
        return new DummyStakingClient();
    }

    @Bean
    @ConditionalOnMissingBean(name = "proposalStateClient")
    public ProposalStateClient proposalStateClient() {
        return new DummyProposalStateClientImpl();
    }

    @Bean
    @ConditionalOnMissingBean(name = "epochNonceClient")
    public EpochNonceClient epochNonceClient() {
        return new DummyEpochNonceClient();
    }

    @Bean
    @ConditionalOnMissingBean
    public RestTemplate restTemplate() {
        //Used by the remote utxo client: its JSON uses Jackson 2 annotations (snake_case)
        return Jackson2RestTemplate.useJackson2(new RestTemplate());
    }

    @Bean
    public DefaultConfigurationCustomizer configurationCustomiser() {
        return (DefaultConfiguration c) -> {
            c.settings()
                    .withRenderQuotedNames(
                            RenderQuotedNames.NEVER
                    );
            //jOOQ 3.20+ maps records into JPA-annotated entities (fetchInto) only with an explicit provider
            c.set(new DefaultAnnotatedPojoMemberProvider());
        };
    }

    @Bean
    public ParallelExecutor executorHelper() {
        return new ParallelExecutor();
    }

    @Bean
    public StoreProperties storeProperties() {
        StoreProperties storeProperties = new StoreProperties();
        storeProperties.setEventPublisherId(properties.getEventPublisherId());
        storeProperties.setSyncAutoStart(properties.isSyncAutoStart());
        storeProperties.setReadOnlyMode(properties.isReadOnlyMode());

        storeProperties.setCardanoHost(properties.getCardano().getHost());
        storeProperties.setCardanoPort(properties.getCardano().getPort());
        storeProperties.setProtocolMagic(properties.getCardano().getProtocolMagic());
        storeProperties.setN2cNodeSocketPath(properties.getCardano().getN2cNodeSocketPath());
        storeProperties.setN2cHost(properties.getCardano().getN2cHost());
        storeProperties.setN2cPort(properties.getCardano().getN2cPort());
        storeProperties.setSubmitApiUrl(properties.getCardano().getSubmitApiUrl());
        storeProperties.setOgmiosUrl(properties.getCardano().getOgmiosUrl());
        storeProperties.setMempoolMonitoringEnabled(properties.getCardano().getMempoolMonitoringEnabled());
        storeProperties.setReturnTxBodyCbor(properties.getCardano().isReturnTxBodyCbor());
        storeProperties.setReturnBlockCbor(properties.getCardano().isReturnBlockCbor());

        storeProperties.setShelleyStartSlot(properties.getCardano().getShelleyStartSlot());
        storeProperties.setShelleyStartBlockhash(properties.getCardano().getShelleyStartBlockhash());
        storeProperties.setShelleyStartBlock(properties.getCardano().getShelleyStartBlock());

        storeProperties.setSyncStartSlot(properties.getCardano().getSyncStartSlot());
        storeProperties.setSyncStartBlockhash(properties.getCardano().getSyncStartBlockhash());
        storeProperties.setSyncStartByronBlockNumber(properties.getCardano().getSyncStartByronBlockNumber());

        storeProperties.setSyncStopSlot(properties.getCardano().getSyncStopSlot());
        storeProperties.setSyncStopBlockhash(properties.getCardano().getSyncStopBlockhash());

        storeProperties.setByronGenesisFile(properties.getCardano().getByronGenesisFile());
        storeProperties.setShelleyGenesisFile(properties.getCardano().getShelleyGenesisFile());
        storeProperties.setAlonzoGenesisFile(properties.getCardano().getAlonzoGenesisFile());
        storeProperties.setConwayGenesisFile(properties.getCardano().getConwayGenesisFile());

        storeProperties.setDevkitNode(properties.getCardano().isDevkitNode());
        storeProperties.setDevkitAdminUrl(properties.getCardano().getDevkitAdminUrl());

        storeProperties.setBlockDiffToStartSyncProtocol(properties.getCardano().getBlockDiffToStartSyncProtocol());
        storeProperties.setCursorNoOfBlocksToKeep(properties.getCardano().getCursorNoOfBlocksToKeep());
        storeProperties.setCursorCleanupInterval(properties.getCardano().getCursorCleanupInterval());

        storeProperties.setKeepAliveInterval(properties.getCardano().getKeepAliveInterval());
        storeProperties.setBlockReceiveDelaySeconds(properties.getBlockReceiveDelaySeconds());
        storeProperties.setDefaultGenesisHash(properties.getCardano().getDefaultGenesisHash());

        //executor properties
        storeProperties.setEnableParallelProcessing(properties.getExecutor().isEnableParallelProcessing());
        storeProperties.setBlockProcessingThreads(properties.getExecutor().getBlockProcessingThreads());
        storeProperties.setEventProcessingThreads(properties.getExecutor().getEventProcessingThreads());

        storeProperties.setBlocksBatchSize(properties.getExecutor().getBlocksBatchSize());
        storeProperties.setBlocksPartitionSize(properties.getExecutor().getBlocksPartitionSize());

        storeProperties.setUseVirtualThreadForBatchProcessing(properties.getExecutor().isUseVirtualThreadForBatchProcessing());
        storeProperties.setUseVirtualThreadForEventProcessing(properties.getExecutor().isUseVirtualThreadForEventProcessing());

        storeProperties.setProcessingThreadsTimeout(properties.getExecutor().getProcessingThreadsTimeout());

        storeProperties.setDbBatchSize(properties.getDb().getBatchSize());
        storeProperties.setDbParallelInsert(properties.getDb().isParallelInsert());

        storeProperties.setParallelWrite(properties.getDb().isParallelWrite());
        storeProperties.setWriteThreadDefaultBatchSize(properties.getDb().getWriteThreadDefaultBatchSize());
        storeProperties.setJooqWriteBatchSize(properties.getDb().getJooqWriteBatchSize());
        storeProperties.setWriteThreadCount(properties.getDb().getWriteThreadCount());

        storeProperties.setMvstoreEnabled(properties.isMvstoreEnabled());
        storeProperties.setMvstorePath(properties.getMvstorePath());

        //N2C Pool properties
        storeProperties.setN2cPoolEnabled(properties.getCardano().isN2cPoolEnabled());
        storeProperties.setN2cPoolMaxTotal(properties.getCardano().getN2cPoolMaxTotal());
        storeProperties.setN2cPoolMinIdle(properties.getCardano().getN2cPoolMinIdle());
        storeProperties.setN2cPoolMaxIdle(properties.getCardano().getN2cPoolMaxIdle());
        storeProperties.setN2cPoolMaxWaitInMillis(properties.getCardano().getN2cPoolMaxWaitInMillis());

        storeProperties.setPluginsEnabled(properties.getPlugins().isEnabled());
        storeProperties.setPluginExitOnError(properties.getPlugins().isExitOnError());
        storeProperties.setPluginVariableProviders(properties.getPlugins().getVariableProviders());
        storeProperties.setPluginInitializers(properties.getPlugins().getInit());
        storeProperties.setFilters(properties.getPlugins().getFilters());
        storeProperties.setPreActions(properties.getPlugins().getPreActions());
        storeProperties.setPostActions(properties.getPlugins().getPostActions());
        storeProperties.setEventHandlers(properties.getPlugins().getEventHandlers());
        storeProperties.setSchedulers(properties.getPlugins().getSchedulers());

        storeProperties.setSchedulerTaskTerminationTimeoutSeconds(properties.getPlugins().getScheduler().getTaskTerminationTimeoutSeconds());
        storeProperties.setPythonVenv(properties.getPlugins().getPython().getVenv());
        storeProperties.setPluginGlobalScripts(properties.getPlugins().getScripts());

        //Plugin files settings
        storeProperties.setPluginFilesRootPath(properties.getPlugins().getFiles().getRootPath());
        storeProperties.setPluginFilesEnableLocks(properties.getPlugins().getFiles().isEnableLocks());

        storeProperties.setMetricsEnabled(properties.getMetrics().isEnabled());
        storeProperties.setPluginMetricsEnabled(properties.getPlugins().getMetrics().isEnabled());
        storeProperties.setPluginApiEnabled(properties.getPlugins().isApiEnabled());

        storeProperties.setContinueOnParseError(properties.isContinueOnParseError());

        //Auto-restart properties
        storeProperties.setAutoRestartEnabled(properties.getAutoRestart().isEnabled());
        storeProperties.setAutoRestartDebounceWindowMs(properties.getAutoRestart().getDebounceWindowMs());
        storeProperties.setAutoRestartMaxAttempts(properties.getAutoRestart().getMaxAttempts());
        storeProperties.setAutoRestartBackoffBaseMs(properties.getAutoRestart().getBackoffBaseMs());
        storeProperties.setAutoRestartWindowMs(properties.getAutoRestart().getWindowMs());
        storeProperties.setAutoRestartRetryIntervalAfterMaxMs(properties.getAutoRestart().getRetryIntervalAfterMaxMs());

        return storeProperties;
    }

}
