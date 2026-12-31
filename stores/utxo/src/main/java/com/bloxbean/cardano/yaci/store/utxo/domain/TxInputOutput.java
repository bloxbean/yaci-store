package com.bloxbean.cardano.yaci.store.utxo.domain;

import com.bloxbean.cardano.yaci.store.common.domain.AddressUtxo;
import com.bloxbean.cardano.yaci.store.common.domain.TxInput;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.*;

import java.util.List;

@Getter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@ToString
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class TxInputOutput {
    private String txHash;
    private List<TxInput> inputs;
    private List<AddressUtxo> outputs;

    /** Position in the order the ledger applies the block. A sub-transaction comes before its parent. */
    private Integer ledgerTxIndex;

    /**
     * Equals the outputs' txIndex if the event does not set it, as for an event from an older publisher; null if there
     * is no output either.
     */
    public Integer getLedgerTxIndex() {
        if (ledgerTxIndex != null || outputs == null || outputs.isEmpty())
            return ledgerTxIndex;
        return outputs.get(0).getTxIndex();
    }
}
