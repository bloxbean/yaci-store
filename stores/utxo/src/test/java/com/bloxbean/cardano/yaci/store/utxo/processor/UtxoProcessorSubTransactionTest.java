package com.bloxbean.cardano.yaci.store.utxo.processor;

import com.bloxbean.cardano.yaci.store.client.staking.StakingClient;
import com.bloxbean.cardano.yaci.store.common.domain.AddressUtxo;
import com.bloxbean.cardano.yaci.store.common.domain.Amt;
import com.bloxbean.cardano.yaci.store.common.domain.TxInput;
import com.bloxbean.cardano.yaci.store.events.TransactionEvent;
import com.bloxbean.cardano.yaci.store.utxo.domain.AddressUtxoEvent;
import com.bloxbean.cardano.yaci.store.utxo.domain.TxInputOutput;
import com.bloxbean.cardano.yaci.store.utxo.storage.AddressStorage;
import com.bloxbean.cardano.yaci.store.utxo.storage.UtxoStorage;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.math.BigInteger;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class UtxoProcessorSubTransactionTest {
    private static final String PARENT = "dac250a5629c8b6f5d76349588ae5b7fd1762ca6523057748d5aa14762682b94";
    private static final String CHILD = "5d76e2e95326df264b9772a1b097957f8eb6a18e7333ab446bac8bb7bfdb92cb";
    private static final String POLICY = "1fd0190f1816f66a28208ce5836f64f54d99bdc2a088fee8e14547ed";

    @Mock
    private UtxoStorage utxoStorage;
    @Mock
    private AddressStorage addressStorage;
    @Mock
    private ApplicationEventPublisher publisher;
    @Mock
    private StakingClient stakingClient;
    @Mock
    private MeterRegistry meterRegistry;
    @Captor
    private ArgumentCaptor<List<TxInput>> spent;
    @Captor
    private ArgumentCaptor<List<AddressUtxo>> unspent;
    @Captor
    private ArgumentCaptor<AddressUtxoEvent> utxoEvent;

    @Test
    void subTransactionPaymentIsSavedUnderItsOwnHash() throws Exception {
        var event = MusashiTransactions.event("musashi-59625", 59_625, 1_338_003, false);
        process(event);

        assertThat(unspent.getValue()).filteredOn(utxo -> utxo.getTxHash().equals(CHILD)).singleElement()
                .satisfies(utxo -> {
                    assertThat(utxo.getOutputIndex()).isZero();
                    assertThat(utxo.getTxIndex()).isZero();
                    assertThat(utxo.getSlot()).isEqualTo(1_338_003);
                    assertThat(utxo.getLovelaceAmount()).isEqualTo(BigInteger.valueOf(74_000_000));
                    assertThat(utxo.getOwnerAddr()).isEqualTo("addr_test1qqz687wgyptmg87zdh3a9m86056det7tutlvjh6kjk79zru"
                            + "yfg6xfxf6kc97cyg4zx36uh9wv3x3g3e98plume75euvq02f2zu");
                    assertThat(utxo.getAmounts()).extracting(Amt::getUnit, Amt::getQuantity).containsExactlyInAnyOrder(
                            tuple("lovelace", BigInteger.valueOf(74_000_000)),
                            tuple(POLICY + "63617264616e6f2d632d76342d737562", BigInteger.ONE),
                            tuple(POLICY + "6c6163652d76342d737562", BigInteger.ONE));
                });
        assertThat(unspent.getValue().stream().map(AddressUtxo::getLovelaceAmount).reduce(BigInteger::add))
                .contains(BigInteger.valueOf(4_983_991_123L));

        var child = event.getTransactions().getFirst().getBody().getSubTransactions().getFirst().getBody();
        assertThat(spent.getValue()).filteredOn(input -> input.getSpentTxHash().equals(CHILD))
                .hasSize(2).hasSameSizeAs(child.getInputs());

        verify(publisher).publishEvent(utxoEvent.capture());
        assertThat(utxoEvent.getValue().getTxInputOutputs())
                .extracting(TxInputOutput::getTxHash, TxInputOutput::getLedgerTxIndex)
                .containsExactly(tuple(CHILD, 0), tuple(PARENT, 1));
    }

    @Test
    void subTransactionsWithoutOutputsStillSpendTheirInputs() throws Exception {
        process(MusashiTransactions.event("musashi-w51-4569", 4_569, 94_153, false));

        assertThat(spent.getValue()).extracting(TxInput::getSpentTxHash).startsWith(
                "3c9d2aa9a5223329985ff10d8845cc2941675c926f97e625bf507a6303fcc359",
                "966f765cdb6b3324c0ad2d767ae8a63416bef7468c064b0eeb1de9329b13f17f",
                "571f4311d731c71ec21809096d6cef1d3cb8262bc617fa2e240722f614a61d9e");
    }

    @Test
    void invalidTransactionSpendsAndCreatesNothingForItsSubTransactions() throws Exception {
        process(MusashiTransactions.event("musashi-59625", 59_625, 1_338_003, true));

        assertThat(spent.getValue()).extracting(TxInput::getSpentTxHash).doesNotContain(CHILD);
        assertThat(unspent.getValue()).extracting(AddressUtxo::getTxHash).doesNotContain(CHILD);
        verify(publisher).publishEvent(utxoEvent.capture());
        assertThat(utxoEvent.getValue().getTxInputOutputs())
                .extracting(TxInputOutput::getTxHash, TxInputOutput::getLedgerTxIndex).containsExactly(tuple(PARENT, 0));
    }

    private void process(TransactionEvent event) {
        new UtxoProcessor(utxoStorage, addressStorage, publisher, stakingClient, meterRegistry)
                .handleTransactionEvent(event);
        verify(utxoStorage).saveSpent(spent.capture());
        verify(utxoStorage).saveUnspent(unspent.capture());
    }
}
