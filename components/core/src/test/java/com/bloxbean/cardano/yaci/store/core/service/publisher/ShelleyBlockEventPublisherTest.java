package com.bloxbean.cardano.yaci.store.core.service.publisher;

import com.bloxbean.cardano.client.common.cbor.CborSpan;
import com.bloxbean.cardano.yaci.core.model.*;
import com.bloxbean.cardano.yaci.core.model.certs.PoolRetirement;
import com.bloxbean.cardano.yaci.core.model.governance.ProposalProcedure;
import com.bloxbean.cardano.yaci.core.model.governance.VotingProcedures;
import com.bloxbean.cardano.yaci.core.model.serializers.TransactionBodySerializer;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.bloxbean.cardano.yaci.helper.listener.TransactionListBuilder;
import com.bloxbean.cardano.yaci.helper.model.Transaction;
import com.bloxbean.cardano.yaci.store.common.config.StoreProperties;
import com.bloxbean.cardano.yaci.store.common.service.CursorService;
import com.bloxbean.cardano.yaci.store.events.*;
import com.bloxbean.cardano.yaci.store.events.domain.TxAuxData;
import com.bloxbean.cardano.yaci.store.events.domain.TxCertificates;
import com.bloxbean.cardano.yaci.store.events.domain.TxGovernance;
import com.bloxbean.cardano.yaci.store.events.domain.TxMintBurn;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.io.ClassPathResource;
import org.springframework.test.util.ReflectionTestUtils;
import org.mockito.stubbing.Answer;
import com.bloxbean.cardano.yaci.store.core.service.SyncSessionGuard;
import com.bloxbean.cardano.yaci.store.events.internal.PreCommitEvent;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ShelleyBlockEventPublisherTest {

    @Mock
    private ApplicationEventPublisher publisher;

    @Mock
    private CursorService cursorService;

    @Mock
    private ExecutorService blockExecutor;

    @Mock
    private ExecutorService eventExecutor;

    private ShelleyBlockEventPublisher shelleyBlockEventPublisher;

    @Captor
    private ArgumentCaptor<Object> eventCaptor;

    @BeforeEach
    void setup() {
        StoreProperties storeProperties = StoreProperties.builder()
                .blocksBatchSize(100)
                .blocksPartitionSize(15)
                .processingThreadsTimeout(5)
                .build();

        shelleyBlockEventPublisher = new ShelleyBlockEventPublisher(
                blockExecutor, eventExecutor, publisher, cursorService, storeProperties);
    }

    @Test
    void shouldNotPublishMintBurnDataForInvalidTransactions() {
        List<Transaction> transactions = List.of(
                validTransactionWithMintData("aaaaaaaaaa9cecf2602f1110e53331a3b305ec668ad57081df98416b30473f5d"),
                invalidTransactionWithMintData("bbbbbbbbbb9cecf2602f1110e53331a3b305ec668ad57081df98416b30473f5d")
        );

        shelleyBlockEventPublisher.publishBlockEvents(eventMetadata(), mockBlock(), transactions);

        var mintBurnEvent = capturePublishedEvent(MintBurnEvent.class);
        assertThat(mintBurnEvent).isNotNull();
        assertThat(mintBurnEvent.getTxMintBurns()).hasSize(1);
        assertThat(mintBurnEvent.getTxMintBurns().get(0).getTxHash()).isEqualTo("aaaaaaaaaa9cecf2602f1110e53331a3b305ec668ad57081df98416b30473f5d");
    }

    @Test
    void shouldSetMintBurnTxIndexCountingInvalidTransactions() {
        List<Transaction> transactions = List.of(
                invalidTransactionWithMintData("bbbbbbbbbb9cecf2602f1110e53331a3b305ec668ad57081df98416b30473f5d"),
                validTransactionWithMintData("aaaaaaaaaa9cecf2602f1110e53331a3b305ec668ad57081df98416b30473f5d")
        );

        shelleyBlockEventPublisher.publishBlockEvents(eventMetadata(), mockBlock(), transactions);

        var mintBurnEvent = capturePublishedEvent(MintBurnEvent.class);
        assertThat(mintBurnEvent).isNotNull();
        assertThat(mintBurnEvent.getTxMintBurns()).hasSize(1);
        assertThat(mintBurnEvent.getTxMintBurns().get(0).getTxIndex()).isEqualTo(1);
    }

    @Test
    void shouldDropZeroQuantityMintEntries() {
        String policyId = "10bebfc941207811e62882f02c0a69c0086f86186a4ef6ec1b5a2b0c";
        Amount zeroMint = Amount.builder()
                .unit(policyId + ".54554e41")
                .policyId(policyId)
                .assetName("TUNA")
                .assetNameBytes("TUNA".getBytes())
                .quantity(BigInteger.ZERO)
                .build();
        Amount positiveMint = Amount.builder()
                .unit(policyId + ".4c4f5244")
                .policyId(policyId)
                .assetName("LORD")
                .assetNameBytes("LORD".getBytes())
                .quantity(BigInteger.ONE)
                .build();

        List<Transaction> transactions = List.of(
                transactionWithMint("aaaaaaaaaa9cecf2602f1110e53331a3b305ec668ad57081df98416b30473f5d", List.of(zeroMint, positiveMint)),
                transactionWithMint("bbbbbbbbbb9cecf2602f1110e53331a3b305ec668ad57081df98416b30473f5d", List.of(zeroMint))
        );

        shelleyBlockEventPublisher.publishBlockEvents(eventMetadata(), mockBlock(), transactions);

        var mintBurnEvent = capturePublishedEvent(MintBurnEvent.class);
        assertThat(mintBurnEvent).isNotNull();
        assertThat(mintBurnEvent.getTxMintBurns()).singleElement().satisfies(txMintBurn -> {
            assertThat(txMintBurn.getTxHash()).isEqualTo("aaaaaaaaaa9cecf2602f1110e53331a3b305ec668ad57081df98416b30473f5d");
            assertThat(txMintBurn.getAmounts()).extracting(Amount::getUnit).containsExactly(policyId + "4c4f5244");
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shouldKeepTxIndexWhenZeroOnlyMintIsDropped(boolean parallel) {
        String policyId = "10bebfc941207811e62882f02c0a69c0086f86186a4ef6ec1b5a2b0c";
        Amount zeroMint = Amount.builder()
                .unit(policyId + ".54554e41").policyId(policyId).assetName("TUNA")
                .assetNameBytes("TUNA".getBytes()).quantity(BigInteger.ZERO).build();
        Amount positiveMint = Amount.builder()
                .unit(policyId + ".4c4f5244").policyId(policyId).assetName("LORD")
                .assetNameBytes("LORD".getBytes()).quantity(BigInteger.ONE).build();
        List<Transaction> transactions = List.of(
                transactionWithMint("bbbbbbbbbb9cecf2602f1110e53331a3b305ec668ad57081df98416b30473f5d", List.of(zeroMint)),
                transactionWithMint("aaaaaaaaaa9cecf2602f1110e53331a3b305ec668ad57081df98416b30473f5d", List.of(positiveMint))
        );

        if (parallel) {
            ExecutorService executor = Executors.newFixedThreadPool(2);
            try {
                ShelleyBlockEventPublisher parallelPublisher = new ShelleyBlockEventPublisher(executor, executor, publisher, cursorService,
                        StoreProperties.builder().blocksBatchSize(100).blocksPartitionSize(15).processingThreadsTimeout(1).build());
                parallelPublisher.publishBlockEventsInParallel(eventMetadata(), mockBlock(), transactions);
                parallelPublisher.processBlocksInParallel();
            } finally {
                executor.shutdownNow();
            }
        } else {
            shelleyBlockEventPublisher.publishBlockEvents(eventMetadata(), mockBlock(), transactions);
        }

        var mintBurnEvent = capturePublishedEvent(MintBurnEvent.class);
        assertThat(mintBurnEvent).isNotNull();
        assertThat(mintBurnEvent.getTxMintBurns()).singleElement().satisfies(txMintBurn -> {
            assertThat(txMintBurn.getTxHash()).isEqualTo("aaaaaaaaaa9cecf2602f1110e53331a3b305ec668ad57081df98416b30473f5d");
            assertThat(txMintBurn.getTxIndex()).isEqualTo(1);
            assertThat(txMintBurn.getAmounts()).extracting(Amount::getUnit).containsExactly(policyId + "4c4f5244");
        });
    }

    private Transaction transactionWithMint(String txHash, List<Amount> mint) {
        return Transaction.builder()
                .txHash(txHash)
                .body(TransactionBody.builder().mint(mint).build())
                .witnesses(emptyWitnesses())
                .invalid(false)
                .build();
    }

    @Test
    void shouldNotPublishCertificateDataForInvalidTransactions() {
        List<Transaction> transactions = List.of(
                validTransactionWithCertificateData("aaaaaaaaaa9cecf2602f1110e53331a3b305ec668ad57081df98416b30473f5d"),
                invalidTransactionWithCertificateData("bbbbbbbbbb9cecf2602f1110e53331a3b305ec668ad57081df98416b30473f5d")
        );

        shelleyBlockEventPublisher.publishBlockEvents(eventMetadata(), mockBlock(), transactions);

        var certEvent = capturePublishedEvent(CertificateEvent.class);
        assertThat(certEvent).isNotNull();
        assertThat(certEvent.getTxCertificatesList()).hasSize(1);
        assertThat(certEvent.getTxCertificatesList().get(0).getTxHash()).isEqualTo("aaaaaaaaaa9cecf2602f1110e53331a3b305ec668ad57081df98416b30473f5d");
    }

    @Test
    void shouldNotPublishGovernanceDataForInvalidTransactions() {
        List<Transaction> transactions = List.of(
                validTransactionWithGovernanceData("aaaaaaaaaa9cecf2602f1110e53331a3b305ec668ad57081df98416b30473f5d"),
                invalidTransactionWithGovernanceData("bbbbbbbbbb9cecf2602f1110e53331a3b305ec668ad57081df98416b30473f5d")
        );

        shelleyBlockEventPublisher.publishBlockEvents(eventMetadata(), mockBlock(), transactions);

        var govEvent = capturePublishedEvent(GovernanceEvent.class);
        assertThat(govEvent).isNotNull();
        assertThat(govEvent.getTxGovernanceList()).hasSize(1);
        assertThat(govEvent.getTxGovernanceList().get(0).getTxHash()).isEqualTo("aaaaaaaaaa9cecf2602f1110e53331a3b305ec668ad57081df98416b30473f5d");
    }

    /** Block X(invalid){C0}, B{C1, C2}, D: C0 is not applied, X still counts, and the children of B come before B. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shouldPublishCertificatesAndGovernanceOfSubTransactionsInLedgerOrder(boolean parallel) {
        List<Transaction> transactions = List.of(
                parentOf("X", true, certificateAndVoteBody("C0")),
                parentOf("B", false, TransactionBody.builder().txHash("C1").outputs(List.of()).build(), certificateAndVoteBody("C2")),
                parentOf("D", false));

        publish(parallel, transactions);

        assertThat(capturePublishedEvent(CertificateEvent.class).getTxCertificatesList())
                .extracting(TxCertificates::getTxHash, TxCertificates::getTxIndex, TxCertificates::getLedgerTxIndex,
                        tx -> tx.getCertificates().size())
                .containsExactly(tuple("C1", 1, 1, 0), tuple("C2", 1, 2, 1), tuple("B", 1, 3, 1), tuple("D", 2, 4, 1));
        assertThat(capturePublishedEvent(GovernanceEvent.class).getTxGovernanceList())
                .extracting(TxGovernance::getTxHash, TxGovernance::getTxIndex, TxGovernance::getLedgerTxIndex)
                .containsExactly(tuple("C2", 1, 2), tuple("B", 1, 3), tuple("D", 2, 4));
    }

    /** Same block shape. C1 mints the token that B burns, C2 has no mint, and C1 and B both have metadata. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shouldPublishMintsAndMetadataOfSubTransactions(boolean parallel) {
        AuxData childMetadata = AuxData.builder().metadataJson("{\"674\":\"child\"}").build();
        AuxData parentMetadata = AuxData.builder().metadataJson("{\"674\":\"parent\"}").build();
        List<Transaction> transactions = List.of(
                mintingParent("X", true, 1, parentMetadata, mintingChild("C0", 1L, childMetadata)),
                mintingParent("B", false, -5, parentMetadata, mintingChild("C1", 7L, childMetadata), mintingChild("C2", null, null)),
                mintingParent("D", false, 3, null));

        publish(parallel, transactions);

        assertThat(capturePublishedEvent(MintBurnEvent.class).getTxMintBurns())
                .extracting(TxMintBurn::getTxHash, TxMintBurn::getTxIndex, tx -> tx.getAmounts().getFirst().getUnit(),
                        tx -> tx.getAmounts().getFirst().getQuantity().intValue())
                .containsExactly(tuple("C1", 1, "policy746f6b656e", 7), tuple("B", 1, "policy746f6b656e", -5),
                        tuple("D", 2, "policy746f6b656e", 3));
        assertThat(capturePublishedEvent(AuxDataEvent.class).getTxAuxDataList())
                .extracting(TxAuxData::getTxHash, TxAuxData::getTxIndex, TxAuxData::getAuxData)
                .containsExactly(tuple("C1", 1, childMetadata), tuple("B", 1, parentMetadata));
    }

    /** Transaction dac250a5... of block 59625 of the Musashi testnet: its sub-transaction mints lace-v4-sub. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shouldPublishTheMintOfAMusashiSubTransaction(boolean parallel) throws Exception {
        byte[] tx = HexUtil.decodeHexString(new ClassPathResource("nested-transaction/musashi-59625.hex")
                .getContentAsString(StandardCharsets.US_ASCII).strip());
        var body = TransactionBodySerializer.INSTANCE.read(CborSpan.of(tx).get(0).bytes(),
                com.bloxbean.cardano.client.spec.Era.Dijkstra);
        var block = Block.builder()
                .era(Era.Dijkstra)
                .header(BlockHeader.builder()
                        .headerBody(HeaderBody.builder().blockNumber(59_625).slot(1_338_003).build()).build())
                .transactionBodies(List.of(body))
                .transactionWitness(List.of(emptyWitnesses()))
                .build();

        publish(parallel, TransactionListBuilder.build(block));

        assertThat(capturePublishedEvent(MintBurnEvent.class).getTxMintBurns()).singleElement().satisfies(mint -> {
            assertThat(mint.getTxHash()).isEqualTo(body.getSubTransactions().getFirst().getBody().getTxHash()).startsWith("5d76e2e9");
            assertThat(mint.getTxIndex()).isZero();
            assertThat(mint.getAmounts()).extracting(Amount::getAssetName, Amount::getQuantity)
                    .containsExactly(tuple("lace-v4-sub", BigInteger.ONE));
        });
    }

    private void publish(boolean parallel, List<Transaction> transactions) {
        if (parallel) {
            runExecutorsInline();
            shelleyBlockEventPublisher.publishBlockEventsInParallel(eventMetadata(), mockBlock(), transactions);
            shelleyBlockEventPublisher.processBlocksInParallel();
        } else {
            shelleyBlockEventPublisher.publishBlockEvents(eventMetadata(), mockBlock(), transactions);
        }
    }

    private Transaction mintingParent(String txHash, boolean invalid, long quantity, AuxData auxData, SubTransaction... children) {
        TransactionBody body = TransactionBody.builder().txHash(txHash).outputs(List.of()).mint(mint(quantity))
                .subTransactions(List.of(children)).build();
        return Transaction.builder().txHash(txHash).body(body).witnesses(emptyWitnesses()).auxData(auxData).invalid(invalid).build();
    }

    private SubTransaction mintingChild(String txHash, Long quantity, AuxData auxData) {
        TransactionBody body = TransactionBody.builder().txHash(txHash).outputs(List.of())
                .mint(quantity == null ? null : mint(quantity)).build();
        return SubTransaction.builder().body(body).witnesses(emptyWitnesses()).auxData(auxData).build();
    }

    private static List<Amount> mint(long quantity) {
        return List.of(Amount.builder().unit("policy.746f6b656e").policyId("policy").assetName("token")
                .assetNameBytes("token".getBytes()).quantity(BigInteger.valueOf(quantity)).build());
    }

    private Transaction parentOf(String txHash, boolean invalid, TransactionBody... children) {
        TransactionBody body = certificateAndVoteBody(txHash).toBuilder()
                .subTransactions(List.of(children).stream()
                        .map(child -> SubTransaction.builder().body(child).witnesses(emptyWitnesses()).build()).toList())
                .build();
        return Transaction.builder().txHash(txHash).body(body).witnesses(emptyWitnesses()).invalid(invalid).build();
    }

    private TransactionBody certificateAndVoteBody(String txHash) {
        return TransactionBody.builder().txHash(txHash).outputs(List.of())
                .certificates(List.of(new PoolRetirement("pool", 30)))
                .votingProcedures(new VotingProcedures())
                .build();
    }

    @Test
    void shouldNotPublishAuxDataForInvalidTransactions() {
        AuxData auxData = new AuxData();

        List<Transaction> transactions = List.of(
                Transaction.builder()
                        .txHash("aaaaaaaaaa9cecf2602f1110e53331a3b305ec668ad57081df98416b30473f5d")
                        .body(minimalBody())
                        .witnesses(emptyWitnesses())
                        .auxData(auxData)
                        .invalid(false)
                        .build(),
                Transaction.builder()
                        .txHash("bbbbbbbbbb9cecf2602f1110e53331a3b305ec668ad57081df98416b30473f5d")
                        .body(minimalBody())
                        .witnesses(emptyWitnesses())
                        .auxData(auxData)
                        .invalid(true)
                        .build()
        );

        shelleyBlockEventPublisher.publishBlockEvents(eventMetadata(), mockBlock(), transactions);

        var auxDataEvent = capturePublishedEvent(AuxDataEvent.class);
        assertThat(auxDataEvent).isNotNull();
        assertThat(auxDataEvent.getTxAuxDataList()).hasSize(1);
        assertThat(auxDataEvent.getTxAuxDataList().get(0).getTxHash()).isEqualTo("aaaaaaaaaa9cecf2602f1110e53331a3b305ec668ad57081df98416b30473f5d");
    }

    @Test
    void shouldSetAuxDataTxIndexCountingInvalidTransactions() {
        AuxData auxData = new AuxData();

        List<Transaction> transactions = List.of(
                Transaction.builder()
                        .txHash("bbbbbbbbbb9cecf2602f1110e53331a3b305ec668ad57081df98416b30473f5d")
                        .body(minimalBody())
                        .witnesses(emptyWitnesses())
                        .auxData(auxData)
                        .invalid(true)
                        .build(),
                Transaction.builder()
                        .txHash("aaaaaaaaaa9cecf2602f1110e53331a3b305ec668ad57081df98416b30473f5d")
                        .body(minimalBody())
                        .witnesses(emptyWitnesses())
                        .auxData(auxData)
                        .invalid(false)
                        .build()
        );

        shelleyBlockEventPublisher.publishBlockEvents(eventMetadata(), mockBlock(), transactions);

        var auxDataEvent = capturePublishedEvent(AuxDataEvent.class);
        assertThat(auxDataEvent).isNotNull();
        assertThat(auxDataEvent.getTxAuxDataList()).hasSize(1);
        assertThat(auxDataEvent.getTxAuxDataList().get(0).getTxIndex()).isEqualTo(1);
    }

    @Test
    void shouldNotPublishUpdateDataForInvalidTransactions() {
        Update update = mock(Update.class);

        List<Transaction> transactions = List.of(
                Transaction.builder()
                        .txHash("aaaaaaaaaa9cecf2602f1110e53331a3b305ec668ad57081df98416b30473f5d")
                        .body(TransactionBody.builder()
                                .update(update)
                                .build())
                        .witnesses(emptyWitnesses())
                        .invalid(false)
                        .build(),
                Transaction.builder()
                        .txHash("bbbbbbbbbb9cecf2602f1110e53331a3b305ec668ad57081df98416b30473f5d")
                        .body(TransactionBody.builder()
                                .update(update)
                                .build())
                        .witnesses(emptyWitnesses())
                        .invalid(true)
                        .build()
        );

        shelleyBlockEventPublisher.publishBlockEvents(eventMetadata(), mockBlock(), transactions);

        var updateEvent = capturePublishedEvent(UpdateEvent.class);
        assertThat(updateEvent).isNotNull();
        assertThat(updateEvent.getUpdates()).hasSize(1);
        assertThat(updateEvent.getUpdates().get(0).getTxHash()).isEqualTo("aaaaaaaaaa9cecf2602f1110e53331a3b305ec668ad57081df98416b30473f5d");
    }

    @Test
    void shouldStillPublishTransactionEventWithInvalidTransactions() {
        List<Transaction> transactions = List.of(
                Transaction.builder()
                        .txHash("aaaaaaaaaa9cecf2602f1110e53331a3b305ec668ad57081df98416b30473f5d")
                        .body(minimalBody())
                        .witnesses(emptyWitnesses())
                        .invalid(false)
                        .build(),
                Transaction.builder()
                        .txHash("bbbbbbbbbb9cecf2602f1110e53331a3b305ec668ad57081df98416b30473f5d")
                        .body(minimalBody())
                        .witnesses(emptyWitnesses())
                        .invalid(true)
                        .build()
        );

        shelleyBlockEventPublisher.publishBlockEvents(eventMetadata(), mockBlock(), transactions);

        var txEvent = capturePublishedEvent(TransactionEvent.class);
        assertThat(txEvent).isNotNull();
        assertThat(txEvent.getTransactions()).hasSize(2);
    }

    @Test
    void shouldNotPublishScriptDataForInvalidTransaction() {
        List<Transaction> transactions = List.of(
                Transaction.builder()
                        .txHash("aaaaaaaaaa9cecf2602f1110e53331a3b305ec668ad57081df98416b30473f5d")
                        .body(minimalBody())
                        .witnesses(emptyWitnesses())
                        .invalid(false)
                        .build(),
                Transaction.builder()
                        .txHash("bbbbbbbbbb9cecf2602f1110e53331a3b305ec668ad57081df98416b30473f5d")
                        .body(minimalBody())
                        .witnesses(emptyWitnesses())
                        .invalid(true)
                        .build()
        );

        shelleyBlockEventPublisher.publishBlockEvents(eventMetadata(), mockBlock(), transactions);

        var scriptEvent = capturePublishedEvent(ScriptEvent.class);
        assertThat(scriptEvent).isNotNull();
        assertThat(scriptEvent.getTxScriptsList()).hasSize(1);
    }

    @Test
    void shouldPublishMintBurnEventWithEmptyDataWhenAllTransactionsInvalid() {
        List<Transaction> transactions = List.of(
                invalidTransactionWithMintData("bbbbbbbbbb9cecf2602f1110e53331a3b305ec668ad57081df98416b30473f5d"),
                invalidTransactionWithMintData("cccccccccc9cecf2602f1110e53331a3b305ec668ad57081df98416b30473f5d")
        );

        shelleyBlockEventPublisher.publishBlockEvents(eventMetadata(), mockBlock(), transactions);

        var mintBurnEvent = capturePublishedEvent(MintBurnEvent.class);
        assertThat(mintBurnEvent).isNotNull();
        assertThat(mintBurnEvent.getTxMintBurns()).isEmpty();
    }

    @Test
    void blockFromAnOldSyncSessionIsNotCommitted() {
        var guard = new com.bloxbean.cardano.yaci.store.core.service.SyncSessionGuard();
        shelleyBlockEventPublisher.setSessionGuard(guard);
        long oldSession = guard.newSession();
        guard.newSession(); //a restart started a new session while this thread was still writing

        guard.enter(oldSession);
        try {
            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                            shelleyBlockEventPublisher.publishBlockEvents(eventMetadata(), mockBlock(), List.of()))
                    .isInstanceOf(com.bloxbean.cardano.yaci.store.core.service.SyncSessionGuard.StaleSyncSessionException.class);
        } finally {
            guard.exit();
        }

        verify(cursorService, never()).setCursor(any());
        verify(publisher, never()).publishEvent(any(com.bloxbean.cardano.yaci.store.events.internal.CommitEvent.class));
    }

    @Test
    void flushFromAnOldSyncSessionLeavesTheCurrentBatchAlone() {
        var guard = new com.bloxbean.cardano.yaci.store.core.service.SyncSessionGuard();
        shelleyBlockEventPublisher.setSessionGuard(guard);
        long oldSession = guard.newSession();
        long newSession = guard.newSession();

        guard.enter(newSession);
        try {
            shelleyBlockEventPublisher.publishBlockEventsInParallel(eventMetadata(), mock(Block.class), List.of());
        } finally {
            guard.exit();
        }

        guard.enter(oldSession);
        try {
            org.assertj.core.api.Assertions.assertThatThrownBy(shelleyBlockEventPublisher::processBlocksInParallel)
                    .isInstanceOf(com.bloxbean.cardano.yaci.store.core.service.SyncSessionGuard.StaleSyncSessionException.class);
        } finally {
            guard.exit();
        }

        List<?> batch = (List<?>) org.springframework.test.util.ReflectionTestUtils.getField(shelleyBlockEventPublisher, "batchBlockList");
        assertThat(batch).hasSize(1);
        verify(cursorService, never()).setCursor(any());
    }

    @Test
    void sessionReplacedDuringCommitEventsDoesNotMoveTheCursor() {
        //#1344 finding 1: a commit listener hangs while a restart starts a new session
        var guard = new SyncSessionGuard();
        shelleyBlockEventPublisher.setSessionGuard(guard);
        long session = guard.newSession();
        lenient().doAnswer(inv -> guard.newSession()).when(publisher).publishEvent(any(PreCommitEvent.class));

        guard.enter(session);
        try {
            assertThatThrownBy(() -> shelleyBlockEventPublisher.publishBlockEvents(eventMetadata(), mockBlock(), List.of()))
                    .isInstanceOf(SyncSessionGuard.StaleSyncSessionException.class);
        } finally {
            guard.exit();
        }

        verify(cursorService, never()).setCursor(any());
    }

    @Test
    void sessionReplacedDuringTheCursorWriteFailsTheBlockTransaction() {
        //The check after the write throws inside the block's transaction, so the cursor is rolled back
        var guard = new SyncSessionGuard();
        shelleyBlockEventPublisher.setSessionGuard(guard);
        long session = guard.newSession();
        doAnswer(inv -> guard.newSession()).when(cursorService).setCursor(any());

        guard.enter(session);
        try {
            assertThatThrownBy(() -> shelleyBlockEventPublisher.publishBlockEvents(eventMetadata(), mockBlock(), List.of()))
                    .isInstanceOf(SyncSessionGuard.StaleSyncSessionException.class);
        } finally {
            guard.exit();
        }
    }

    @Test
    void sessionReplacedDuringCommitEventsOfABatchDoesNotMoveTheCursor() {
        runExecutorsInline();
        var guard = new SyncSessionGuard();
        shelleyBlockEventPublisher.setSessionGuard(guard);
        long session = guard.newSession();
        lenient().doAnswer(inv -> guard.newSession()).when(publisher).publishEvent(any(PreCommitEvent.class));

        guard.enter(session);
        try {
            shelleyBlockEventPublisher.publishBlockEventsInParallel(eventMetadata(), mockBlock(), List.of());
            assertThatThrownBy(shelleyBlockEventPublisher::processBlocksInParallel)
                    .isInstanceOf(SyncSessionGuard.StaleSyncSessionException.class);
        } finally {
            guard.exit();
        }

        verify(publisher).publishEvent(any(PreCommitEvent.class));
        verify(cursorService, never()).setCursor(any());
    }

    @Test
    void oldFlushWaitingForTheBatchLockLeavesTheNewBatchAlone() throws Exception {
        //#1344 finding 2: the old flush passes the session check, then waits for the lock while a new session starts
        //and queues a block
        runExecutorsInline();
        var guard = new SyncSessionGuard();
        shelleyBlockEventPublisher.setSessionGuard(guard);
        long oldSession = guard.newSession();
        List<?> batch = (List<?>) ReflectionTestUtils.getField(shelleyBlockEventPublisher, "batchBlockList");

        BlockedCall oldFlush;
        synchronized (batch) {
            oldFlush = startBlockedOn(guard, oldSession, shelleyBlockEventPublisher::processBlocksInParallel);

            long newSession = guard.newSession();
            guard.enter(newSession);
            try {
                shelleyBlockEventPublisher.publishBlockEventsInParallel(eventMetadata(), mock(Block.class), List.of());
            } finally {
                guard.exit();
            }
        }
        Throwable oldError = oldFlush.await();

        assertThat(oldError).isNotNull();
        assertThat(batch).hasSize(1);
        verify(cursorService, never()).setCursor(any());
    }

    @Test
    void oldEnqueueWaitingForTheBatchLockDoesNotAddToTheNewBatch() throws Exception {
        //A block of the old session must not be committed by the session that replaced it
        var guard = new SyncSessionGuard();
        shelleyBlockEventPublisher.setSessionGuard(guard);
        long oldSession = guard.newSession();
        List<?> batch = (List<?>) ReflectionTestUtils.getField(shelleyBlockEventPublisher, "batchBlockList");

        BlockedCall oldEnqueue;
        synchronized (batch) {
            oldEnqueue = startBlockedOn(guard, oldSession, () ->
                    shelleyBlockEventPublisher.publishBlockEventsInParallel(eventMetadata(), mock(Block.class), List.of()));

            long newSession = guard.newSession();
            guard.enter(newSession);
            try {
                shelleyBlockEventPublisher.publishBlockEventsInParallel(eventMetadata(), mock(Block.class), List.of());
            } finally {
                guard.exit();
            }
        }
        Throwable oldError = oldEnqueue.await();

        assertThat(oldError).isInstanceOf(SyncSessionGuard.StaleSyncSessionException.class);
        assertThat(batch).hasSize(1);
    }

    private void runExecutorsInline() {
        Answer<Void> runInline = inv -> {
            ((Runnable) inv.getArgument(0)).run();
            return null;
        };
        lenient().doAnswer(runInline).when(blockExecutor).execute(any());
        lenient().doAnswer(runInline).when(eventExecutor).execute(any());
    }

    /**
     * Starts the call on a thread of the given session and waits until it is blocked on a lock the test holds.
     */
    static BlockedCall startBlockedOn(SyncSessionGuard guard, long session, Runnable call) throws InterruptedException {
        var error = new AtomicReference<Throwable>();
        var thread = new Thread(() -> {
            guard.enter(session);
            try {
                call.run();
            } catch (Throwable e) {
                error.set(e);
            } finally {
                guard.exit();
            }
        });
        thread.start();
        long deadline = System.currentTimeMillis() + 10_000;
        while (thread.getState() != Thread.State.BLOCKED) {
            if (System.currentTimeMillis() > deadline)
                throw new AssertionError("Call did not block on the lock, state: " + thread.getState());
            Thread.sleep(5);
        }
        return new BlockedCall(thread, error);
    }

    record BlockedCall(Thread thread, AtomicReference<Throwable> error) {
        /**
         * Call after releasing the lock: waits for the call to end and returns what it threw (null: nothing).
         */
        Throwable await() throws InterruptedException {
            thread.join(10_000);
            assertThat(thread.isAlive()).isFalse();
            return error.get();
        }
    }

    private EventMetadata eventMetadata() {
        return EventMetadata.builder()
                .era(Era.Babbage)
                .protocolMagic(1)
                .epochNumber(29)
                .block(190253)
                .blockHash("82af2e80f94c60678b32b5b17da46b12e4095745a6c2a5ae841e0c89434a8b35")
                .blockTime(1666609974)
                .prevBlockHash("0080bd77e570d254a6c6bd34917c96a9e99d4e1eee227bb77d276b6483071bcb")
                .slot(10926774)
                .build();
    }

    private Block mockBlock() {
        Block block = mock(Block.class);
        BlockHeader header = mock(BlockHeader.class);
        when(block.getHeader()).thenReturn(header);
        return block;
    }

    private TransactionBody minimalBody() {
        return TransactionBody.builder().build();
    }

    private Witnesses emptyWitnesses() {
        return Witnesses.builder().build();
    }

    private Transaction validTransactionWithMintData(String txHash) {
        return Transaction.builder()
                .txHash(txHash)
                .body(TransactionBody.builder()
                        .mint(List.of(Amount.builder()
                                .unit("eeeeeee2939a1b471771fd28d89bda0d224b4f9cb69ff67e9c48397d4e46543238")
                                .policyId("eeeeeee2939a1b471771fd28d89bda0d224b4f9cb69ff67e9c48397d")
                                .assetName("NFTxx")
                                .assetNameBytes(new byte[0])
                                .quantity(BigInteger.TEN)
                                .build()))
                        .build())
                .witnesses(emptyWitnesses())
                .invalid(false)
                .build();
    }

    private Transaction invalidTransactionWithMintData(String txHash) {
        return Transaction.builder()
                .txHash(txHash)
                .body(TransactionBody.builder()
                        .mint(List.of(Amount.builder()
                                .unit("ddddddd2939a1b471771fd28d89bda0d224b4f9cb69ff67e9c48397d4e46543238")
                                .policyId("ddddddd2939a1b471771fd28d89bda0d224b4f9cb69ff67e9c48397d")
                                .assetName("NFTyy")
                                .assetNameBytes(new byte[0])
                                .quantity(BigInteger.TEN)
                                .build()))
                        .build())
                .witnesses(emptyWitnesses())
                .invalid(true)
                .build();
    }

    private Transaction validTransactionWithCertificateData(String txHash) {
        return Transaction.builder()
                .txHash(txHash)
                .body(TransactionBody.builder()
                        .certificates(List.of())
                        .build())
                .witnesses(emptyWitnesses())
                .invalid(false)
                .build();
    }

    private Transaction invalidTransactionWithCertificateData(String txHash) {
        return Transaction.builder()
                .txHash(txHash)
                .body(TransactionBody.builder()
                        .certificates(List.of())
                        .build())
                .witnesses(emptyWitnesses())
                .invalid(true)
                .build();
    }

    private Transaction validTransactionWithGovernanceData(String txHash) {
        return Transaction.builder()
                .txHash(txHash)
                .body(TransactionBody.builder()
                        .proposalProcedures(List.of(mock(ProposalProcedure.class)))
                        .votingProcedures(mock(VotingProcedures.class))
                        .build())
                .witnesses(emptyWitnesses())
                .invalid(false)
                .build();
    }

    private Transaction invalidTransactionWithGovernanceData(String txHash) {
        return Transaction.builder()
                .txHash(txHash)
                .body(TransactionBody.builder()
                        .proposalProcedures(List.of(mock(ProposalProcedure.class)))
                        .votingProcedures(mock(VotingProcedures.class))
                        .build())
                .witnesses(emptyWitnesses())
                .invalid(true)
                .build();
    }

    @SuppressWarnings("unchecked")
    private <T> T capturePublishedEvent(Class<T> eventType) {
        verify(publisher, atLeastOnce()).publishEvent(eventCaptor.capture());

        return eventCaptor.getAllValues().stream()
                .filter(eventType::isInstance)
                .map(eventType::cast)
                .findFirst()
                .orElse(null);
    }
}
