package com.bloxbean.cardano.yaci.store.transaction.processor;

import com.bloxbean.cardano.yaci.core.model.SubTransaction;
import com.bloxbean.cardano.yaci.core.model.TransactionBody;
import com.bloxbean.cardano.yaci.core.model.VkeyWitness;
import com.bloxbean.cardano.yaci.core.model.Witnesses;
import com.bloxbean.cardano.yaci.helper.model.Transaction;
import com.bloxbean.cardano.yaci.store.client.utxo.DummyUtxoClient;
import com.bloxbean.cardano.yaci.store.events.ErrorEvent;
import com.bloxbean.cardano.yaci.store.events.EventMetadata;
import com.bloxbean.cardano.yaci.store.events.TransactionEvent;
import com.bloxbean.cardano.yaci.store.transaction.TransactionStoreProperties;
import com.bloxbean.cardano.yaci.store.transaction.domain.Txn;
import com.bloxbean.cardano.yaci.store.transaction.domain.TxnCbor;
import com.bloxbean.cardano.yaci.store.transaction.domain.TxnWitness;
import com.bloxbean.cardano.yaci.store.transaction.storage.InvalidTransactionStorage;
import com.bloxbean.cardano.yaci.store.transaction.storage.TransactionCborStorage;
import com.bloxbean.cardano.yaci.store.transaction.storage.TransactionStorage;
import com.bloxbean.cardano.yaci.store.transaction.storage.TransactionWitnessStorage;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.math.BigInteger;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class TransactionProcessorSubTransactionTest {
    @Mock
    private TransactionStorage transactionStorage;
    @Mock
    private TransactionCborStorage transactionCborStorage;
    @Mock
    private TransactionWitnessStorage transactionWitnessStorage;
    @Mock
    private InvalidTransactionStorage invalidTransactionStorage;
    @Mock
    private ApplicationEventPublisher publisher;
    @Captor
    private ArgumentCaptor<List<Txn>> txns;
    @Captor
    private ArgumentCaptor<List<TxnCbor>> cbors;
    @Captor
    private ArgumentCaptor<List<TxnWitness>> witnesses;

    @Test
    void savesARowForEachSubTransaction() {
        processor(TransactionStoreProperties.builder().saveCbor(true).build()).handleTransactionEvent(event());

        verify(transactionStorage).saveAll(txns.capture());
        assertThat(txns.getValue())
                .extracting(Txn::getTxHash, Txn::getTxIndex, Txn::getParentTxHash, Txn::getSubTxIndex, Txn::getFee)
                .containsExactly(
                        tuple("a0", 0, null, null, BigInteger.valueOf(100)),
                        tuple("c1", 1, "b0", 0, null),
                        tuple("c2", 1, "b0", 1, null),
                        tuple("b0", 1, null, null, BigInteger.valueOf(200)),
                        tuple("d0", 2, null, null, BigInteger.valueOf(300)));
        assertThat(txns.getValue()).allSatisfy(txn -> {
            assertThat(txn.getSlot()).isEqualTo(200);
            assertThat(txn.getInvalid()).isFalse();
        });

        verify(transactionCborStorage).save(cbors.capture());
        assertThat(cbors.getValue()).extracting(TxnCbor::getTxHash).containsExactly("a0", "c1", "c2", "b0", "d0");
    }

    @Test
    void savesFullCborOfTopLevelTransactionsOnly() {
        processor(TransactionStoreProperties.builder().saveFullTxCbor(true).build()).handleTransactionEvent(event());

        verify(transactionCborStorage).save(cbors.capture());
        assertThat(cbors.getValue()).extracting(TxnCbor::getTxHash).containsExactly("a0", "b0", "d0");
        verify(publisher, never()).publishEvent(any(ErrorEvent.class));
    }

    @Test
    void savesTheWitnessesOfSubTransactions() {
        processor(TransactionStoreProperties.builder().saveWitness(true).build()).handleTransactionWitnesses(event());

        verify(transactionWitnessStorage).saveAll(witnesses.capture());
        assertThat(witnesses.getValue()).extracting(TxnWitness::getTxHash)
                .containsExactly("a0", "c1", "c2", "b0", "d0");
    }

    private TransactionProcessor processor(TransactionStoreProperties properties) {
        return new TransactionProcessor(transactionStorage, transactionCborStorage, transactionWitnessStorage,
                invalidTransactionStorage, new ObjectMapper(), new FeeResolver(new DummyUtxoClient()), publisher,
                properties);
    }

    private static TransactionEvent event() {
        return new TransactionEvent(EventMetadata.builder().block(10).slot(200).blockHash("block10").build(),
                List.of(transaction("a0", 100), transaction("b0", 200, "c1", "c2"), transaction("d0", 300)));
    }

    private static Transaction transaction(String txHash, long fee, String... children) {
        var subTransactions = List.of(children).stream()
                .map(child -> SubTransaction.builder().body(body(child).build()).witnesses(witness()).build())
                .toList();
        return Transaction.builder().blockNumber(10).slot(200).txHash(txHash)
                .txCbor("84a0a0f5f6").witnesses(witness())
                .body(body(txHash).fee(BigInteger.valueOf(fee)).subTransactions(subTransactions).build())
                .build();
    }

    private static TransactionBody.TransactionBodyBuilder body(String txHash) {
        return TransactionBody.builder().txHash(txHash).cbor("a0").inputs(Set.of()).outputs(List.of());
    }

    private static Witnesses witness() {
        return Witnesses.builder().vkeyWitnesses(List.of(new VkeyWitness("00".repeat(32), "00".repeat(64)))).build();
    }
}
