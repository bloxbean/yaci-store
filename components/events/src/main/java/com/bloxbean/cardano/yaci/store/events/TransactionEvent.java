package com.bloxbean.cardano.yaci.store.events;

import com.bloxbean.cardano.yaci.helper.model.Transaction;
import com.bloxbean.cardano.yaci.store.events.domain.AppliedTransaction;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.util.List;

@Getter
@AllArgsConstructor
@NoArgsConstructor
@Builder
public class TransactionEvent {
    private EventMetadata metadata;
    /**
     * The top-level transactions, in block order.
     */
    private List<Transaction> transactions;

    /**
     * The top-level transactions and their sub-transactions, in ledger order. Not a getter, so it is not serialized.
     */
    public List<AppliedTransaction> appliedTransactions() {
        return AppliedTransaction.from(transactions);
    }
}
