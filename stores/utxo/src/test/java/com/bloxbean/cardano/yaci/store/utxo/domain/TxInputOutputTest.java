package com.bloxbean.cardano.yaci.store.utxo.domain;

import com.bloxbean.cardano.yaci.store.common.domain.AddressUtxo;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TxInputOutputTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void ledgerTxIndex_isKeptWhenSet_alsoThroughJson() throws Exception {
        TxInputOutput child = TxInputOutput.builder().outputs(outputsAt(3)).ledgerTxIndex(5).build();

        assertThat(child.getLedgerTxIndex()).isEqualTo(5);
        assertThat(objectMapper.readValue(objectMapper.writeValueAsString(child), TxInputOutput.class).getLedgerTxIndex())
                .isEqualTo(5);
    }

    @Test
    void ledgerTxIndex_isTheTxIndexOfTheOutputs_whenAnOlderEventDoesNotSetIt() throws Exception {
        TxInputOutput older = objectMapper.readValue(
                "{\"tx_hash\":\"aa\",\"inputs\":[],\"outputs\":" + objectMapper.writeValueAsString(outputsAt(3)) + "}",
                TxInputOutput.class);

        assertThat(older.getLedgerTxIndex()).isEqualTo(3);
    }

    @Test
    void ledgerTxIndex_isNull_withoutAPositionAndWithoutOutputs() {
        assertThat(TxInputOutput.builder().build().getLedgerTxIndex()).isNull();
        assertThat(TxInputOutput.builder().outputs(List.of()).build().getLedgerTxIndex()).isNull();
    }

    private static List<AddressUtxo> outputsAt(int txIndex) {
        return List.of(AddressUtxo.builder().txHash("aa").outputIndex(0).txIndex(txIndex).build());
    }
}
