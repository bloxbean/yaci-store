package com.bloxbean.cardano.yaci.store.events.domain;

import com.bloxbean.cardano.yaci.core.model.governance.ProposalProcedure;
import com.bloxbean.cardano.yaci.core.model.governance.VotingProcedures;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.util.List;

@Getter
@AllArgsConstructor
@NoArgsConstructor
@Builder
public class TxGovernance {
    private String txHash;
    /** Position of the top-level transaction in the block; a sub-transaction has its parent's. */
    private int txIndex;
    private VotingProcedures votingProcedures;
    private List<ProposalProcedure> proposalProcedures;

    /** Position in the order the ledger applies the block. A sub-transaction comes before its parent. */
    private Integer ledgerTxIndex;

    /** Equals txIndex if the event does not set it, as for an event from an older publisher. */
    public int getLedgerTxIndex() {
        return ledgerTxIndex != null ? ledgerTxIndex : txIndex;
    }
}
