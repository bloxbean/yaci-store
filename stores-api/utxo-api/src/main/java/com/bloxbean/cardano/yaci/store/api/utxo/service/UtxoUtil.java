package com.bloxbean.cardano.yaci.store.api.utxo.service;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.yaci.store.common.domain.AddressUtxo;
import com.bloxbean.cardano.yaci.store.common.domain.Utxo;
import com.bloxbean.cardano.yaci.store.common.util.StringUtil;
import lombok.extern.slf4j.Slf4j;

import java.util.stream.Collectors;

@Slf4j
class UtxoUtil {

    public static Utxo addressUtxoToUtxo(AddressUtxo addressUtxo) {
        //If datahash is not set but inline datum is there, set datahash: blake2b-256 of the datum bytes as on chain,
        //without decoding and re-encoding them, which can change the bytes and so the hash
        String dataHash = addressUtxo.getDataHash();
        try {
            if (StringUtil.isEmpty(dataHash) && !StringUtil.isEmpty(addressUtxo.getInlineDatum())) {
                byte[] inlineDatumBytes = HexUtil.decodeHexString(addressUtxo.getInlineDatum());
                dataHash = HexUtil.encodeHexString(Blake2bUtil.blake2bHash256(inlineDatumBytes));
            }
        } catch (Exception e) {
            log.error("Invalid inline datum found in utxo tx : {}, index: {}, inline_datum: {}", addressUtxo.getTxHash(), addressUtxo.getOutputIndex(), addressUtxo.getInlineDatum());
        }

        return Utxo.builder()
                .txHash(addressUtxo.getTxHash())
                .outputIndex(addressUtxo.getOutputIndex())
                .address(addressUtxo.getOwnerAddr())
                .amount(addressUtxo.getAmounts().stream()
                        .map(amt -> {
                            String unit = amt.getUnit();
                            if (unit != null && unit.contains("."))
                                unit = unit.replace(".", "");//TODO -- Done to make it compatible with Blockfrost or CCL backend
                            return new Utxo.Amount(unit, amt.getQuantity());
                        })
                        .collect(Collectors.toList()))
                .dataHash(dataHash)
                .inlineDatum(addressUtxo.getInlineDatum())
                .referenceScriptHash(addressUtxo.getReferenceScriptHash())
                .epoch(addressUtxo.getEpoch())
                .blockNumber(addressUtxo.getBlockNumber())
                .blockTime(addressUtxo.getBlockTime())
                .block(addressUtxo.getBlockHash())
                .build();
    }
}
