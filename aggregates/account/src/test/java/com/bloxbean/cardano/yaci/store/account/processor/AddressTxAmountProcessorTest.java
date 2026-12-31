package com.bloxbean.cardano.yaci.store.account.processor;

import com.bloxbean.cardano.yaci.store.account.AccountStoreProperties;
import com.bloxbean.cardano.yaci.store.account.domain.AddressTxAmount;
import com.bloxbean.cardano.yaci.store.account.storage.AddressTxAmountStorage;
import com.bloxbean.cardano.yaci.store.client.utxo.UtxoClient;
import com.bloxbean.cardano.yaci.store.common.domain.AddressUtxo;
import com.bloxbean.cardano.yaci.store.common.domain.Amt;
import com.bloxbean.cardano.yaci.store.common.domain.TxInput;
import com.bloxbean.cardano.yaci.store.common.domain.UtxoKey;
import com.bloxbean.cardano.yaci.store.events.EventMetadata;
import com.bloxbean.cardano.yaci.store.events.internal.PreCommitEvent;
import com.bloxbean.cardano.yaci.store.utxo.domain.AddressUtxoEvent;
import com.bloxbean.cardano.yaci.store.utxo.domain.TxInputOutput;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AddressTxAmountProcessorTest {
    private static final String ADDRESS = "addr_test1vzpwq95z3xyum8vqndgdd9mdnmafh3djcxnc6jemlgdmswcve6tkw";

    private final AddressTxAmountStorage storage = mock(AddressTxAmountStorage.class);
    private final UtxoClient utxoClient = mock(UtxoClient.class);
    private final UtxoClient retryableUtxoClient = mock(UtxoClient.class);

    @Test
    void savesTheSpendOfATransactionWithoutOutputs() {
        when(utxoClient.getUtxosByIds(anyList())).thenReturn(List.of(spentUtxo()));

        assertThat(process()).extracting(AddressTxAmount::getTxHash, AddressTxAmount::getAddress, AddressTxAmount::getQuantity)
                .containsExactly(tuple("child", ADDRESS, BigInteger.valueOf(-5_000_000)));
    }

    /** In a parallel sync the spent output may not be written yet; it is then resolved before the commit. */
    @Test
    void savesTheSpendWhenTheInputIsResolvedBeforeTheCommit() {
        when(utxoClient.getUtxosByIds(anyList())).thenReturn(List.of());
        when(retryableUtxoClient.getUtxosByIds(anyList())).thenReturn(List.of(spentUtxo()));

        assertThat(process()).extracting(AddressTxAmount::getQuantity).containsExactly(BigInteger.valueOf(-5_000_000));
    }

    private List<AddressTxAmount> process() {
        // Copied when saved: the processor clears its list afterwards.
        List<AddressTxAmount> saved = new ArrayList<>();
        doAnswer(invocation -> saved.addAll(invocation.getArgument(0))).when(storage).save(anyList());

        var properties = new AccountStoreProperties();
        properties.setSaveAddressTxAmount(true);
        var processor = new AddressTxAmountProcessor(storage, utxoClient, retryableUtxoClient, properties);
        var metadata = EventMetadata.builder().block(4_569).slot(94_153).build();
        var input = TxInput.builder().txHash("funding").outputIndex(0).spentTxHash("child").build();

        processor.processAddressUtxoEvent(new AddressUtxoEvent(metadata,
                List.of(new TxInputOutput("child", List.of(input), List.of(), 0))));
        processor.handleRemainingTxInputOuputs(new PreCommitEvent(metadata));

        return saved;
    }

    private static AddressUtxo spentUtxo() {
        return AddressUtxo.builder().txHash("funding").outputIndex(0).ownerAddr(ADDRESS)
                .amounts(List.of(Amt.builder().unit("lovelace").quantity(BigInteger.valueOf(5_000_000)).build()))
                .build();
    }
}
