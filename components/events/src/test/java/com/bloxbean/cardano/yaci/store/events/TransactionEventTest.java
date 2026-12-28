package com.bloxbean.cardano.yaci.store.events;

import com.bloxbean.cardano.yaci.core.model.Amount;
import com.bloxbean.cardano.yaci.core.model.SubTransaction;
import com.bloxbean.cardano.yaci.core.model.TransactionBody;
import com.bloxbean.cardano.yaci.core.model.TransactionOutput;
import com.bloxbean.cardano.yaci.core.model.Witnesses;
import com.bloxbean.cardano.yaci.helper.model.Transaction;
import com.bloxbean.cardano.yaci.helper.model.Utxo;
import com.bloxbean.cardano.yaci.store.events.domain.AppliedTransaction;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

class TransactionEventTest {

    @Test
    void appliedTransactions_listsSubTransactionsBeforeTheirParent() {
        var event = event(transaction("A", false), transaction("B", false, "C1", "C2"), transaction("D", false));

        assertThat(event.appliedTransactions())
                .extracting(tx -> tx.transaction().getTxHash(), AppliedTransaction::txIndex,
                        AppliedTransaction::parentTxHash, AppliedTransaction::subTxIndex)
                .containsExactly(
                        tuple("A", 0, null, null),
                        tuple("C1", 1, "B", 0),
                        tuple("C2", 1, "B", 1),
                        tuple("B", 1, null, null),
                        tuple("D", 2, null, null));
        assertThat(event.getTransactions()).extracting(Transaction::getTxHash).containsExactly("A", "B", "D");
    }

    @Test
    void appliedTransactions_buildsTheSubTransactionFromItsBody() {
        var parent = transaction("B", false, "C1");

        var child = event(parent).appliedTransactions().getFirst().transaction();

        var subTransaction = parent.getBody().getSubTransactions().getFirst();
        assertThat(child.getBody()).isSameAs(subTransaction.getBody());
        assertThat(child.getWitnesses()).isSameAs(subTransaction.getWitnesses());
        assertThat(child.getSlot()).isEqualTo(parent.getSlot());
        assertThat(child.getBlockNumber()).isEqualTo(parent.getBlockNumber());
        assertThat(child.isInvalid()).isFalse();
        assertThat(child.getUtxos()).extracting(Utxo::getTxHash, Utxo::getIndex, Utxo::getAddress)
                .containsExactly(tuple("C1", 0, "addr-0"), tuple("C1", 1, "addr-1"));
    }

    @Test
    void appliedTransactions_leavesOutTheSubTransactionsOfAnInvalidTransaction() {
        assertThat(event(transaction("B", true, "C1", "C2")).appliedTransactions())
                .extracting(tx -> tx.transaction().getTxHash()).containsExactly("B");
    }

    @Test
    void appliedTransactions_numbersTheTransactionsInLedgerOrder() {
        var event = event(transaction("A", false), transaction("B", false, "C1", "C2"),
                transaction("X", true, "C3"), transaction("D", false));

        assertThat(event.appliedTransactions())
                .extracting(tx -> tx.transaction().getTxHash(), AppliedTransaction::ledgerTxIndex)
                .containsExactly(tuple("A", 0), tuple("C1", 1), tuple("C2", 2), tuple("B", 3),
                        tuple("X", 4), tuple("D", 5));
    }

    @Test
    void appliedTransactions_isNotSerialized() {
        var json = new ObjectMapper().valueToTree(event(transaction("B", false, "C1")));

        assertThat(json.fieldNames()).toIterable().containsExactlyInAnyOrder("metadata", "transactions");
    }

    private static TransactionEvent event(Transaction... transactions) {
        return new TransactionEvent(EventMetadata.builder().build(), List.of(transactions));
    }

    private static Transaction transaction(String txHash, boolean invalid, String... children) {
        var subTransactions = children.length == 0 ? null : List.of(children).stream()
                .map(child -> SubTransaction.builder().body(body(child).build()).witnesses(new Witnesses()).build())
                .toList();
        return Transaction.builder().blockNumber(10).slot(200).txHash(txHash).invalid(invalid)
                .body(body(txHash).subTransactions(subTransactions).build())
                .build();
    }

    private static TransactionBody.TransactionBodyBuilder body(String txHash) {
        return TransactionBody.builder().txHash(txHash).inputs(Set.of()).outputs(List.of(output(0), output(1)));
    }

    private static TransactionOutput output(int index) {
        return TransactionOutput.builder().address("addr-" + index)
                .amounts(List.of(Amount.builder().unit("lovelace").quantity(BigInteger.TEN).build())).build();
    }
}
