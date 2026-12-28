package com.bloxbean.cardano.yaci.store.events.domain;

import com.bloxbean.cardano.yaci.core.model.SubTransaction;
import com.bloxbean.cardano.yaci.core.model.TransactionBody;
import com.bloxbean.cardano.yaci.core.model.TransactionOutput;
import com.bloxbean.cardano.yaci.helper.model.Transaction;
import com.bloxbean.cardano.yaci.helper.model.Utxo;

import java.util.ArrayList;
import java.util.List;

/**
 * A top-level transaction or a Dijkstra sub-transaction, as applied by the ledger.
 *
 * @param transaction   the transaction; for a sub-transaction, built from its body
 * @param txIndex       position of the top-level transaction in the block; a sub-transaction has its parent's
 * @param parentTxHash  hash of the parent; null for a top-level transaction
 * @param subTxIndex    0-based position in the parent's sub-transactions; null for a top-level transaction
 * @param ledgerTxIndex 0-based position in the order the ledger applies the block, counting invalid transactions
 */
public record AppliedTransaction(Transaction transaction, int txIndex, String parentTxHash, Integer subTxIndex,
                                 int ledgerTxIndex) {

    public boolean isSubTransaction() {
        return parentTxHash != null;
    }

    /**
     * Lists the transactions of a block in ledger order: the sub-transactions of a transaction, then the transaction
     * itself. An invalid transaction applies only its collateral, so its sub-transactions are left out.
     */
    public static List<AppliedTransaction> from(List<Transaction> transactions) {
        List<AppliedTransaction> applied = new ArrayList<>();
        for (int txIndex = 0; txIndex < transactions.size(); txIndex++) {
            Transaction transaction = transactions.get(txIndex);
            List<SubTransaction> subTransactions = transaction.getBody() == null
                    ? null : transaction.getBody().getSubTransactions();
            if (!transaction.isInvalid() && subTransactions != null) {
                for (int i = 0; i < subTransactions.size(); i++) {
                    applied.add(new AppliedTransaction(toTransaction(transaction, subTransactions.get(i)),
                            txIndex, transaction.getTxHash(), i, applied.size()));
                }
            }
            applied.add(new AppliedTransaction(transaction, txIndex, null, null, applied.size()));
        }
        return applied;
    }

    private static Transaction toTransaction(Transaction parent, SubTransaction subTransaction) {
        TransactionBody body = subTransaction.getBody();
        return Transaction.builder()
                .blockNumber(parent.getBlockNumber())
                .slot(parent.getSlot())
                .txHash(body.getTxHash())
                .body(body)
                .utxos(toUtxos(body))
                .witnesses(subTransaction.getWitnesses())
                .auxData(subTransaction.getAuxData())
                .build();
    }

    // Yaci lists only the outputs of top-level transactions.
    private static List<Utxo> toUtxos(TransactionBody body) {
        List<Utxo> utxos = new ArrayList<>();
        for (int index = 0; index < body.getOutputs().size(); index++) {
            TransactionOutput output = body.getOutputs().get(index);
            utxos.add(Utxo.builder()
                    .txHash(body.getTxHash())
                    .index(index)
                    .address(output.getAddress())
                    .amounts(output.getAmounts())
                    .datumHash(output.getDatumHash())
                    .inlineDatum(output.getInlineDatum())
                    .scriptRef(output.getScriptRef())
                    .inlineDatumHash(output.getInlineDatumHash())
                    .referenceScriptHash(output.getReferenceScriptHash())
                    .build());
        }
        return utxos;
    }
}
