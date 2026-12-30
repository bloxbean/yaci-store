package com.bloxbean.cardano.yaci.store.transaction.processor;

import com.bloxbean.cardano.client.crypto.KeyGenUtil;
import com.bloxbean.cardano.yaci.core.model.BootstrapWitness;
import com.bloxbean.cardano.yaci.core.model.TransactionOutput;
import com.bloxbean.cardano.yaci.core.model.VkeyWitness;
import com.bloxbean.cardano.yaci.core.model.Witnesses;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.bloxbean.cardano.yaci.core.util.Tuple;
import com.bloxbean.cardano.yaci.helper.model.Transaction;
import com.bloxbean.cardano.yaci.store.common.aspect.EnableIf;
import com.bloxbean.cardano.yaci.store.common.domain.Amt;
import com.bloxbean.cardano.yaci.store.common.domain.TxOuput;
import com.bloxbean.cardano.yaci.store.common.domain.UtxoKey;
import com.bloxbean.cardano.yaci.store.common.util.AmountUtil;
import com.bloxbean.cardano.yaci.store.common.util.ErrorCode;
import com.bloxbean.cardano.yaci.store.events.ErrorEvent;
import com.bloxbean.cardano.yaci.store.events.EventMetadata;
import com.bloxbean.cardano.yaci.store.events.TransactionEvent;
import com.bloxbean.cardano.yaci.store.events.internal.PreCommitEvent;
import com.bloxbean.cardano.yaci.store.transaction.TransactionStoreConfiguration;
import com.bloxbean.cardano.yaci.store.transaction.TransactionStoreProperties;
import com.bloxbean.cardano.yaci.store.transaction.domain.InvalidTransaction;
import com.bloxbean.cardano.yaci.store.transaction.domain.TxWitnessType;
import com.bloxbean.cardano.yaci.store.transaction.domain.Txn;
import com.bloxbean.cardano.yaci.store.transaction.domain.TxnCbor;
import com.bloxbean.cardano.yaci.store.transaction.domain.TxnWitness;
import com.bloxbean.cardano.yaci.store.transaction.domain.event.TxnEvent;
import com.bloxbean.cardano.yaci.store.transaction.storage.InvalidTransactionStorage;
import com.bloxbean.cardano.yaci.store.transaction.storage.TransactionCborStorage;
import com.bloxbean.cardano.yaci.store.transaction.storage.TransactionStorage;
import com.bloxbean.cardano.yaci.store.transaction.storage.TransactionWitnessStorage;
import com.bloxbean.cardano.yaci.store.transaction.util.TxSizeUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

@Component
@RequiredArgsConstructor
@EnableIf(TransactionStoreConfiguration.STORE_TRANSACTION_ENABLED)
@Slf4j
public class TransactionProcessor {
    public static final String CHAINCODE = "chaincode";
    public static final String ATTRIBUTES = "attributes";

    private final TransactionStorage transactionStorage;
    private final TransactionCborStorage transactionCborStorage;

    private final TransactionWitnessStorage transactionWitnessStorage;
    private final InvalidTransactionStorage invalidTransactionStorage;
    private final ObjectMapper objectMapper;
    private final FeeResolver feeResolver;
    private final ApplicationEventPublisher publisher;
    private final TransactionStoreProperties transactionStoreProperties;

    //To keep invalid transactions in a batch if any to resolve fee
    private List<Tuple<Txn, Transaction>> invalidUnresolvedFeeTxns = Collections.synchronizedList(new ArrayList<>());

    @EventListener
    @Order(3)
    @Transactional
    public void handleTransactionEvent(TransactionEvent event) {
        List<Txn> txList = new ArrayList<>();
        List<TxnCbor> txnCborList = new ArrayList<>();
        //saveFullTxCbor works standalone -- it doesn't require saveCbor to also be enabled.
        boolean collectCbor = transactionStoreProperties.isSaveCbor() || transactionStoreProperties.isSaveFullTxCbor();

        event.appliedTransactions().forEach(appliedTransaction -> {
            Transaction transaction = appliedTransaction.transaction();
            List<UtxoKey> inputs = transaction.getBody().getInputs().stream()
                    .map(transactionInput -> new UtxoKey(transactionInput.getTransactionId(), transactionInput.getIndex()))
                    .collect(Collectors.toList());


            AtomicInteger index = new AtomicInteger(0);
            List<UtxoKey> outputs = transaction.getBody().getOutputs().stream()
                    .map(transactionOutput -> new UtxoKey(transaction.getTxHash(), index.getAndIncrement()))
                    .collect(Collectors.toList());
            //reset
            index.set(0);

            List<UtxoKey> collateralInputs = null;
            if (transaction.getBody().getCollateralInputs() != null) {
                collateralInputs = transaction.getBody().getCollateralInputs().stream()
                        .map(transactionInput -> new UtxoKey(transactionInput.getTransactionId(), transactionInput.getIndex()))
                        .collect(Collectors.toList());
            }

            List<UtxoKey> referenceInputs = null;
            if (transaction.getBody().getReferenceInputs() != null) {
                referenceInputs = transaction.getBody().getReferenceInputs().stream()
                        .map(transactionInput -> new UtxoKey(transactionInput.getTransactionId(), transactionInput.getIndex()))
                        .collect(Collectors.toList());
            }

            BigInteger fee = feeResolver.resolveFee(transaction);

            Txn txn = Txn.builder()
                    .txHash(transaction.getTxHash())
                    .blockHash(event.getMetadata().getBlockHash())
                    .blockNumber(transaction.getBlockNumber())
                    .blockTime(event.getMetadata().getBlockTime())
                    .slot(transaction.getSlot())
                    .txIndex(appliedTransaction.txIndex())
                    .parentTxHash(appliedTransaction.parentTxHash())
                    .subTxIndex(appliedTransaction.subTxIndex())
                    .epoch(event.getMetadata().getEpochNumber())
                    .inputs(inputs)
                    .outputs(outputs)
                    .fee(fee)
                    .ttl(transaction.getBody().getTtl())
                    .auxiliaryDataHash(transaction.getBody().getAuxiliaryDataHash())
                    .validityIntervalStart(transaction.getBody().getValidityIntervalStart())
                    .scriptDataHash(transaction.getBody().getScriptDataHash())
                    .collateralInputs(collateralInputs)
                    .requiredSigners(transaction.getBody().getRequiredSigners())
                    .collateralReturnJson(convertOutput(transaction.getBody().getCollateralReturn()))
                    .netowrkId(transaction.getBody().getNetowrkId())
                    .totalCollateral(transaction.getBody().getTotalCollateral())
                    .collateralReturn(new UtxoKey(transaction.getTxHash(), outputs.size()))
                    .referenceInputs(referenceInputs)
                    .treasuryDonation(transaction.getBody().getDonation())
                    .invalid(transaction.isInvalid())
                    .build();

            //A sub transaction has no full tx cbor of its own
            if (collectCbor && !(appliedTransaction.isSubTransaction() && transactionStoreProperties.isSaveFullTxCbor())) {
                collectTransactionCbor(transaction, txnCborList);
            }

            if (fee == null && transaction.isInvalid()) { //will be resolved in pre-commit event as it can't be resolved now due to parallel processing.
                invalidUnresolvedFeeTxns.add(new Tuple<>(txn, transaction));
            } else {
                txList.add(txn);
            }

            if (transaction.isInvalid())
                saveInvalidTransaction(event.getMetadata(), transaction);
        });

        if (txList.size() > 0) {
            transactionStorage.saveAll(txList);

            //Publish txn event for valid transactions
            publisher.publishEvent(new TxnEvent(event.getMetadata(), txList));
        }

        if (!txnCborList.isEmpty()) {
            transactionCborStorage.save(txnCborList);
        }
    }

    //Resolve collateral fee for invalid transactions -- Required during parallel processing
    @EventListener
    @Transactional
    public void handleCollateralFee(PreCommitEvent preCommitEvent) {
        if (invalidUnresolvedFeeTxns.isEmpty())
            return;

        try {
            //Handle collateral fee
            for (var invalidTx : invalidUnresolvedFeeTxns) {
                var fee = feeResolver.resolveFee(invalidTx._2);
                if (fee == null) {
                    log.error("Fee not found for transaction. Something is wrong : {}", invalidTx._2.getBody().getTxHash());
                    publisher.publishEvent(ErrorEvent.builder()
                            .block(invalidTx._1.getBlockNumber())
                            .errorCode(ErrorCode.DATA_MISSING_ERROR.name())
                            .reason("Collateral fee unresolved; transaction fee stored as null")
                            .details("tx_hash: " + invalidTx._1.getTxHash() + ", block_hash: " + invalidTx._1.getBlockHash())
                            .build());
                }

                invalidTx._1.setFee(fee);
                transactionStorage.saveAll(List.of(invalidTx._1));
            }

            if (invalidUnresolvedFeeTxns.size() > 0) {
                //Publish txn event for invalid transactions
                publisher.publishEvent(new TxnEvent(preCommitEvent.getMetadata(),
                        invalidUnresolvedFeeTxns.stream().map(t -> t._1).toList()));
            }
        } finally {
            invalidUnresolvedFeeTxns.clear();
        }
    }

    private void saveInvalidTransaction(EventMetadata metadata, Transaction transaction) {
        //insert invalid transactions
        InvalidTransaction invalidTransaction = InvalidTransaction.builder()
                .txHash(transaction.getTxHash())
                .slot(metadata.getSlot())
                .blockHash(metadata.getBlockHash())
                .transaction(transaction)
                .build();
        invalidTransactionStorage.save(invalidTransaction);
    }


    @EventListener
    @Transactional
    public void handleTransactionWitnesses(TransactionEvent event) {
        if (!transactionStoreProperties.isSaveWitness()) {
            return;
        }

        List<TxnWitness> txnWitnesses = new ArrayList<>();
        int index = 0;
        for (var appliedTransaction : event.appliedTransactions()) {
            Transaction transaction = appliedTransaction.transaction();
            if (transaction.isInvalid() || transaction.getWitnesses() == null)
                continue;

            Witnesses witnesses = transaction.getWitnesses();

            var vkeyWitnessList = witnesses.getVkeyWitnesses();
            var bootstrapWitnessList = witnesses.getBootstrapWitnesses();

            if (vkeyWitnessList != null && vkeyWitnessList.size() > 0) {
                for (VkeyWitness vkeyWitness: vkeyWitnessList) {
                    TxnWitness txnWitness = TxnWitness.builder()
                            .txHash(transaction.getTxHash())
                            .index(index++)
                            .pubKey(vkeyWitness.getKey())
                            .signature(vkeyWitness.getSignature())
                            .type(TxWitnessType.VKEY_WITNESS)
                            .slot(event.getMetadata().getSlot())
                            .build();
                    txnWitness.setPubKeyhash(getKeyHash(txnWitness.getPubKey()));
                    txnWitnesses.add(txnWitness);
                }
            }

            if (bootstrapWitnessList != null && bootstrapWitnessList.size() > 0) {
                for (BootstrapWitness bootstrapWitness : bootstrapWitnessList) {
                    TxnWitness txnWitness = TxnWitness.builder()
                            .txHash(transaction.getTxHash())
                            .index(index++)
                            .pubKey(bootstrapWitness.getPublicKey())
                            .signature(bootstrapWitness.getSignature())
                            .type(TxWitnessType.BOOTSTRAP_WITNESS)
                            .slot(event.getMetadata().getSlot())
                            .build();
                    txnWitness.setPubKeyhash(getKeyHash(txnWitness.getPubKey()));

                    ObjectNode objectNode = objectMapper.createObjectNode();
                    objectNode.put(CHAINCODE, bootstrapWitness.getChainCode());
                    objectNode.put(ATTRIBUTES, bootstrapWitness.getAttributes());
                    txnWitness.setAdditionalData(objectNode);

                    txnWitnesses.add(txnWitness);
                }
            }

        }

        if (txnWitnesses.size() > 0)
            transactionWitnessStorage.saveAll(txnWitnesses);
    }

    private String getKeyHash(String pubKey) {
        try {
            return KeyGenUtil.getKeyHash(HexUtil.decodeHexString(pubKey));
        } catch (Exception e) {
            log.error("Error generating keyhash for key : " + pubKey, e);
        }
        return null;
    }

    private void collectTransactionCbor(Transaction transaction, List<TxnCbor> txnCborList) {
        if (transaction == null || transaction.getBody() == null) {
            return;
        }

        String cborHex;
        if (transactionStoreProperties.isSaveFullTxCbor()) {
            //Yaci returns null when it can't splice the exact bytes; falling back to body cbor would be silently wrong.
            cborHex = transaction.getTxCbor();
            if (cborHex == null || cborHex.isEmpty()) {
                log.error("Full tx cbor not available for transaction {}. Skipping cbor storage for this transaction.", transaction.getTxHash());
                publisher.publishEvent(ErrorEvent.builder()
                        .block(transaction.getBlockNumber())
                        .errorCode(ErrorCode.DATA_MISSING_ERROR.name())
                        .reason("Full transaction cbor not available")
                        .details("tx_hash: " + transaction.getTxHash())
                        .build());
                return;
            }
        } else {
            cborHex = transaction.getBody().getCbor();
        }

        if (cborHex == null || cborHex.isEmpty()) {
            log.debug("No CBOR data available for transaction {} (YaciConfig.INSTANCE.setReturnTxBodyCbor(true) may not be set)", transaction.getTxHash());
            return;
        }

        byte[] cborData = HexUtil.decodeHexString(cborHex);
        //Ledger size needs the full tx; a body-only cbor can't give it
        Integer cborSize = transactionStoreProperties.isSaveFullTxCbor() ? TxSizeUtil.ledgerSize(cborData) : null;

        txnCborList.add(TxnCbor.builder()
                .txHash(transaction.getTxHash())
                .cborData(cborData)
                .cborSize(cborSize)
                .slot(transaction.getSlot())
                .build());
    }

    private TxOuput convertOutput(TransactionOutput output) {
        if (output == null)
            return null;
        List<Amt> amounts = AmountUtil.withoutZeroQuantityAssets(output.getAmounts()).stream().map(amount ->
                        Amt.builder()
                                .unit(amount.getUnit())
                                .policyId(amount.getPolicyId())
                                .assetName(amount.getAssetName().replace('\u0000', ' '))
                                .quantity(amount.getQuantity())
                                .build())
                .collect(Collectors.toList());

        TxOuput txOuput = TxOuput.builder()
                .address(output.getAddress())
                .dataHash(output.getDatumHash())
                .inlineDatum(output.getInlineDatum())
                .referenceScriptHash(output.getScriptRef())
                .amounts(amounts)
                .build();

        return txOuput;
    }

}
