package com.bloxbean.cardano.yaci.store.utxo;

import com.bloxbean.cardano.yaci.store.common.config.StoreProperties;
import com.bloxbean.cardano.yaci.store.common.service.CursorService;
import com.bloxbean.cardano.yaci.store.common.service.StoreStateService;
import com.bloxbean.cardano.yaci.store.utxo.storage.AddressStorage;
import com.bloxbean.cardano.yaci.store.utxo.storage.UtxoStorage;
import com.bloxbean.cardano.yaci.store.utxo.storage.UtxoStorageReader;
import com.bloxbean.cardano.yaci.store.utxo.storage.impl.AddressStorageImpl;
import com.bloxbean.cardano.yaci.store.utxo.storage.impl.UtxoCache;
import com.bloxbean.cardano.yaci.store.utxo.storage.impl.UtxoStorageImpl;
import com.bloxbean.cardano.yaci.store.utxo.storage.impl.UnspentTableUtxoStorageReader;
import com.bloxbean.cardano.yaci.store.utxo.storage.impl.UnspentUtxoTable;
import com.bloxbean.cardano.yaci.store.utxo.storage.impl.UtxoStorageReaderImpl;
import com.bloxbean.cardano.yaci.store.utxo.storage.impl.repository.TxInputRepository;
import com.bloxbean.cardano.yaci.store.utxo.storage.impl.repository.UtxoRepository;
import org.jooq.DSLContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.persistence.autoconfigure.EntityScan;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;

@Configuration
@ConditionalOnProperty(
        prefix = "store.utxo",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = true
)
@ComponentScan(basePackages = {"com.bloxbean.cardano.yaci.store.utxo"})
@EnableJpaRepositories( basePackages = {"com.bloxbean.cardano.yaci.store.utxo"})
@EntityScan(basePackages = {"com.bloxbean.cardano.yaci.store.utxo"})
@EnableTransactionManagement
@EnableScheduling
public class UtxoStoreConfiguration {
    public static final String STORE_UTXO_ENABLED = "store.utxo.enabled";
    public static final String STORE_UTXO_PRUNING_ENABLED = "store.utxo.pruning-enabled";

    @Bean
    @ConditionalOnMissingBean
    public UnspentUtxoTable unspentUtxoTable(UtxoStoreProperties utxoStoreProperties, DSLContext dslContext,
                                             PlatformTransactionManager transactionManager,
                                             ObjectProvider<StoreStateService> storeStateService,
                                             ObjectProvider<CursorService> cursorService,
                                             ObjectProvider<StoreProperties> storeProperties) {
        //In read-only mode there is no CursorService: the table then checks the cursor in the database itself
        return new UnspentUtxoTable(utxoStoreProperties, dslContext, transactionManager,
                storeStateService.getIfAvailable(), cursorService.getIfAvailable(), storeProperties.getIfAvailable());
    }

    @Bean
    @ConditionalOnMissingBean
    public UtxoStorage utxoStorage(UtxoRepository utxoRepository,
                                   TxInputRepository spentOutputRepository,
                                   DSLContext dslContext,
                                   UtxoCache utxoCache,
                                   PlatformTransactionManager transactionManager,
                                   UnspentUtxoTable unspentUtxoTable) {
        return new UtxoStorageImpl(utxoRepository, spentOutputRepository, dslContext, utxoCache, transactionManager,
                unspentUtxoTable);
    }

    @Bean
    @ConditionalOnMissingBean
    public UtxoStorageReader utxoStorageReader(UtxoRepository utxoRepository, DSLContext dslContext,
                                               UtxoStoreProperties utxoStoreProperties,
                                               UnspentUtxoTable unspentUtxoTable) {
        UtxoStorageReader reader = new UtxoStorageReaderImpl(utxoRepository, dslContext);
        return utxoStoreProperties.isUnspentTableReadEnabled()
                ? new UnspentTableUtxoStorageReader(reader, dslContext, unspentUtxoTable::isReadable)
                : reader;
    }

    @Bean
    @ConditionalOnMissingBean
    public AddressStorage addressStorage(DSLContext dslContext, StoreProperties storeProperties) {
        return new AddressStorageImpl(dslContext, storeProperties);
    }
}
