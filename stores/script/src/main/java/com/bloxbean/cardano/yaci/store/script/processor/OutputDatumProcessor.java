package com.bloxbean.cardano.yaci.store.script.processor;

import com.bloxbean.cardano.yaci.core.model.TransactionOutput;
import com.bloxbean.cardano.yaci.helper.model.Transaction;
import com.bloxbean.cardano.yaci.store.common.aspect.EnableIf;
import com.bloxbean.cardano.yaci.store.common.util.StringUtil;
import com.bloxbean.cardano.yaci.store.events.EventMetadata;
import com.bloxbean.cardano.yaci.store.events.TransactionEvent;
import com.bloxbean.cardano.yaci.store.events.internal.CommitEvent;
import com.bloxbean.cardano.yaci.store.script.domain.Datum;
import com.bloxbean.cardano.yaci.store.script.domain.DatumEvent;
import com.bloxbean.cardano.yaci.store.script.domain.OutputDatumContext;
import com.bloxbean.cardano.yaci.store.script.domain.WitnessDatumContext;
import com.bloxbean.cardano.yaci.store.script.storage.DatumStorage;
import com.bloxbean.cardano.yaci.store.script.helper.AppliedOutput;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import java.util.stream.Collectors;

import static com.bloxbean.cardano.yaci.store.script.ScriptStoreConfiguration.STORE_SCRIPT_ENABLED;
import static com.bloxbean.cardano.yaci.store.script.helper.ScriptUtil.getDatumHash;

@Component
@RequiredArgsConstructor
@EnableIf(STORE_SCRIPT_ENABLED)
@Slf4j
public class OutputDatumProcessor {
    private final DatumStorage datumStorage;
    private final ApplicationEventPublisher publisher;

    @EventListener
    @Transactional
    public void handleOutputDatumInTransaction(TransactionEvent transactionEvent) {
        List<Transaction> transactions = transactionEvent.getTransactions();
        for (int txIndex = 0; txIndex < transactions.size(); txIndex++) {
            handleOutputDatums(transactionEvent.getMetadata(), transactions.get(txIndex), txIndex);
        }
    }

    private void handleOutputDatums(EventMetadata metadata, Transaction transaction, int txIndex) {
        //Get both inline datum / datum hash from outputs
        List<OutputDatumContext> outputDatumContexts = AppliedOutput.from(transaction)
                .map(appliedOutput -> {
                    var output = appliedOutput.output();
                    return output.getDatumHash() != null || output.getInlineDatum() != null
                            ? getDatumFromTxOut(output, transaction.getTxHash(), appliedOutput.index(), metadata.getSlot())
                            : null;
                })
                .filter(Objects::nonNull)
                .collect(Collectors.toList());

        //Final map to keep unique datums
        Map<String, Datum> datumHashToDatumMap = new HashMap<>();

        outputDatumContexts.forEach(datumContext -> datumHashToDatumMap.put(datumContext.getDatum().getHash(), datumContext.getDatum()));

        //If datum value exists in witnessset, create a map for such values
        Map<String, WitnessDatumContext> witnessDatumMap = transaction.isInvalid()
                ? Collections.emptyMap() : findWitnessDatum(transaction, metadata.getSlot());
        if (witnessDatumMap.size() > 0) {
            witnessDatumMap.forEach((hash, datumContext) -> {
                datumHashToDatumMap.put(hash, datumContext.getDatum());
            });
        }

        Collection<Datum> datumList = datumHashToDatumMap.values();
        //Filter out datum with datum value
        datumList = datumList.stream()
                .filter(datum -> !StringUtil.isEmpty(datum.getDatum()))
                .toList();

        if (datumList.size() > 0) {
            if (log.isTraceEnabled())
                log.trace("Found datumList >> " + datumList.size());

            datumList.forEach(datum -> datum.setTxIndex(txIndex));
            datumStorage.saveAll(datumList);
        }

        if ( outputDatumContexts.size() > 0 || witnessDatumMap.size() > 0) {
            //biz event
            publisher.publishEvent(new DatumEvent(metadata, outputDatumContexts, witnessDatumMap.values().stream().toList()));
        }
    }

    private static OutputDatumContext getDatumFromTxOut(TransactionOutput txOuput, String txHash, Integer outputIndex, long slot) {
        try {
            if (txOuput.getDatumHash() == null && txOuput.getInlineDatum() != null) {
                String datumHash = getDatumHash(txOuput.getInlineDatum());
                var datum = Datum.builder()
                        .hash(datumHash)
                        .datum(txOuput.getInlineDatum())
                        .createdAtTx(txHash)
                        .slot(slot)
                        .build();
                return OutputDatumContext.builder()
                        .txHash(txHash)
                        .outputIndex(outputIndex)
                        .outputAddress(txOuput.getAddress())
                        .datum(datum)
                        .build();
            } else {
                var datum = Datum.builder()
                        .hash(txOuput.getDatumHash())
                        .datum(txOuput.getInlineDatum())
                        .createdAtTx(txHash)
                        .slot(slot)
                        .build();
                return OutputDatumContext.builder()
                        .txHash(txHash)
                        .outputIndex(outputIndex)
                        .outputAddress(txOuput.getAddress())
                        .datum(datum)
                        .build();
            }
        } catch (Exception e) {
            throw new RuntimeException("Datum parsing error", e);
        }
    }

    private Map<String, WitnessDatumContext> findWitnessDatum(Transaction transaction, long slot) {
        if (transaction.getWitnesses().getDatums() == null)
            return Collections.EMPTY_MAP;

        Map<String, WitnessDatumContext> datumHashMap = new HashMap<>();
        transaction.getWitnesses().getDatums()
                .stream()
                .forEach(datum -> {
                    String datumHash = datum.getHash();
                    if (datumHash != null) {
                        var witnessDatumContext = WitnessDatumContext.builder()
                                .txHash(transaction.getTxHash())
                                .datum(Datum.builder()
                                        .hash(datumHash)
                                        .datum(datum.getCbor())
                                        .createdAtTx(transaction.getTxHash())
                                        .slot(slot)
                                        .build())
                                .build();

                        datumHashMap.put(datumHash, witnessDatumContext);
                    }
                });

        return datumHashMap;
    }

    @EventListener
    public void handleEvent(CommitEvent commitEvent) {
        datumStorage.handleCommit(commitEvent);
    }
}
