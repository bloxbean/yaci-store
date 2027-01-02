package com.bloxbean.cardano.yaci.store.script.storage.impl;

import com.bloxbean.cardano.yaci.core.model.Redeemer;
import com.bloxbean.cardano.yaci.core.model.TransactionBody;
import com.bloxbean.cardano.yaci.core.model.TransactionOutput;
import com.bloxbean.cardano.yaci.core.model.Witnesses;
import com.bloxbean.cardano.yaci.helper.model.Transaction;
import com.bloxbean.cardano.yaci.store.common.config.StoreProperties;
import com.bloxbean.cardano.yaci.store.common.executor.ParallelExecutor;
import com.bloxbean.cardano.yaci.store.events.EventMetadata;
import com.bloxbean.cardano.yaci.store.events.TransactionEvent;
import com.bloxbean.cardano.yaci.store.events.internal.BatchBlocksProcessedEvent;
import com.bloxbean.cardano.yaci.store.events.internal.CommitEvent;
import com.bloxbean.cardano.yaci.store.events.model.internal.BatchBlock;
import com.bloxbean.cardano.yaci.store.script.domain.Datum;
import com.bloxbean.cardano.yaci.store.script.helper.RedeemerDatumMatcher;
import com.bloxbean.cardano.yaci.store.script.helper.ScriptContext;
import com.bloxbean.cardano.yaci.store.script.helper.TxScriptFinder;
import com.bloxbean.cardano.yaci.store.script.helper.ScriptUtil;
import com.bloxbean.cardano.yaci.store.script.processor.OutputDatumProcessor;
import com.bloxbean.cardano.yaci.store.script.processor.ScriptRedeemerDatumProcessor;
import com.bloxbean.cardano.yaci.store.script.storage.DatumStorage;
import com.bloxbean.cardano.yaci.store.script.storage.ScriptStorage;
import com.bloxbean.cardano.yaci.store.script.storage.TxScriptStorage;
import com.bloxbean.cardano.yaci.store.script.storage.impl.model.DatumEntity;
import com.bloxbean.cardano.yaci.store.script.storage.impl.repository.DatumRepository;
import org.jooq.DSLContext;
import org.jooq.conf.RenderQuotedNames;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jooq.autoconfigure.DefaultConfigurationCustomizer;
import org.springframework.boot.jooq.test.autoconfigure.AutoConfigureJooq;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

//PostgreSQL SQL on H2: for the H2 dialect, jOOQ drops the value of a column named like its table (datum.datum)
@DataJpaTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:datumdb;MODE=PostgreSQL",
        "spring.jooq.sql-dialect=POSTGRES"
})
@AutoConfigureJooq
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(DatumStorageImplTest.JooqTestConfig.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED) //handleCommit() writes in its own transaction
class DatumStorageImplTest {
    //Datum and transactions of issue #1440, on preprod
    private static final String HASH = "6af89835216796d57c9b0a9198d4b147adb23b56be7502f3a455d8daa89d2232";
    private static final String FIRST_TX = "81b55b36f078fbca8707c213c04f9739a926020e35beac06a33bf1e5d7eacd2f";
    private static final String LATER_TX = "75b640882f49347766b8b4460a165705dec3f4f8b58f1628f3f5373ab9e7e858";
    private static final long FIRST_SLOT = 128356563;
    private static final long LATER_SLOT = 128356664;

    @Autowired
    private DatumRepository repository;

    @Autowired
    private DatumStorage datumStorage;

    @AfterEach
    void deleteDatums() {
        repository.deleteAll();
    }

    @Test
    void handleCommit_laterBlockSavedFirst_keepsFirstTransaction() {
        //The blocks of a batch are processed in parallel, so a later block can save its datums first
        datumStorage.saveAll(List.of(datum(LATER_TX, LATER_SLOT)));
        datumStorage.saveAll(List.of(datum(FIRST_TX, FIRST_SLOT)));

        assertStored(FIRST_TX, FIRST_SLOT);
    }

    @Test
    void handleCommit_earlierBlockSavedFirst_keepsFirstTransaction() {
        datumStorage.saveAll(List.of(datum(FIRST_TX, FIRST_SLOT)));
        datumStorage.saveAll(List.of(datum(LATER_TX, LATER_SLOT)));

        assertStored(FIRST_TX, FIRST_SLOT);
    }

    @Test
    void handleCommit_sameBlock_keepsTransactionSavedFirst() {
        //The transactions of a block are processed in order
        datumStorage.saveAll(List.of(datum(FIRST_TX, FIRST_SLOT)));
        datumStorage.saveAll(List.of(datum(LATER_TX, FIRST_SLOT)));

        assertStored(FIRST_TX, FIRST_SLOT);
    }

    @Test
    void handleCommit_slotMissing_keepsDatumWithSlot() {
        datumStorage.saveAll(List.of(datum(LATER_TX, null)));
        datumStorage.saveAll(List.of(datum(FIRST_TX, FIRST_SLOT)));

        assertStored(FIRST_TX, FIRST_SLOT);
    }

    //Redeemer data and datums are saved by two processors, which can run in either order for the same block
    @ParameterizedTest
    @CsvSource({
            "false, true,  true",
            "false, true,  false",
            "false, false, true",
            "false, false, false",
            "true,  true,  true",
            "true,  true,  false",
            "true,  false, true",
            "true,  false, false"
    })
    void sameBlock_bothProcessors_keepsFirstTransactionInBlock(boolean parallelMode, boolean redeemerDataInFirstTx,
                                                               boolean redeemerProcessorFirst) {
        String cbor = "d87980";
        String hash = ScriptUtil.getDatumHash(cbor);

        Transaction redeemerTx = transaction(redeemerDataInFirstTx ? FIRST_TX : LATER_TX, List.of(),
                List.of(Redeemer.builder()
                        .data(com.bloxbean.cardano.yaci.core.model.Datum.builder().hash(hash).cbor(cbor).build())
                        .build()));
        Transaction datumTx = transaction(redeemerDataInFirstTx ? LATER_TX : FIRST_TX,
                List.of(TransactionOutput.builder().inlineDatum(cbor).build()), null);

        TransactionEvent event = TransactionEvent.builder()
                .metadata(EventMetadata.builder().slot(FIRST_SLOT).parallelMode(parallelMode).build())
                .transactions(redeemerDataInFirstTx ? List.of(redeemerTx, datumTx) : List.of(datumTx, redeemerTx))
                .build();

        RedeemerDatumMatcher redeemerMatcher = mock(RedeemerDatumMatcher.class);
        when(redeemerMatcher.findScriptsForRedeemers(any(), any())).thenReturn(redeemerTx.getWitnesses().getRedeemers()
                .stream()
                .map(redeemer -> {
                    ScriptContext scriptContext = new ScriptContext();
                    scriptContext.setRedeemer(redeemer);
                    return scriptContext;
                })
                .toList());
        var redeemerProcessor = new ScriptRedeemerDatumProcessor(mock(TxScriptStorage.class), mock(ScriptStorage.class),
                datumStorage, redeemerMatcher, mock(TxScriptFinder.class), mock(ApplicationEventPublisher.class));
        var outputProcessor = new OutputDatumProcessor(datumStorage, mock(ApplicationEventPublisher.class));

        ReflectionTestUtils.setField(redeemerProcessor, "blockBatchPartitionSize", 10);
        Runnable saveRedeemerData = parallelMode
                ? () -> redeemerProcessor.handleScriptTransactionEventForBlockCacheList(new BatchBlocksProcessedEvent(event.getMetadata(),
                        List.of(new BatchBlock(event.getMetadata(), null, event.getTransactions()))))
                : () -> redeemerProcessor.handleScriptTransactionEvent(event);

        if (redeemerProcessorFirst) {
            saveRedeemerData.run();
            outputProcessor.handleOutputDatumInTransaction(event);
        } else {
            outputProcessor.handleOutputDatumInTransaction(event);
            saveRedeemerData.run();
        }
        datumStorage.handleCommit(CommitEvent.builder().build());

        assertThat(repository.findAll())
                .extracting(DatumEntity::getHash, DatumEntity::getCreatedAtTx)
                .containsExactly(tuple(hash, FIRST_TX));
    }

    private Transaction transaction(String txHash, List<TransactionOutput> outputs, List<Redeemer> redeemers) {
        return Transaction.builder()
                .txHash(txHash)
                .body(TransactionBody.builder().outputs(outputs).build())
                .witnesses(Witnesses.builder().redeemers(redeemers).build())
                .build();
    }

    private void assertStored(String txHash, long slot) {
        datumStorage.handleCommit(CommitEvent.builder().build());

        assertThat(repository.findAll())
                .extracting(DatumEntity::getHash, DatumEntity::getCreatedAtTx, DatumEntity::getSlot)
                .containsExactly(tuple(HASH, txHash, slot));
    }

    private Datum datum(String txHash, Long slot) {
        return Datum.builder()
                .hash(HASH)
                .datum("d87980")
                .createdAtTx(txHash)
                .slot(slot)
                .build();
    }

    @TestConfiguration
    static class JooqTestConfig {
        @Bean
        DatumStorage datumStorage(DatumRepository repository, DSLContext dsl, PlatformTransactionManager transactionManager) {
            return new DatumStorageImpl(repository, dsl, new ParallelExecutor(), new StoreProperties(), transactionManager);
        }

        @Bean
        DefaultConfigurationCustomizer jooqSettings() {
            return configuration -> configuration.settings()
                    .withRenderQuotedNames(RenderQuotedNames.NEVER);
        }
    }
}
