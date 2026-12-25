package com.bloxbean.cardano.yaci.store.utxo.processor;

import com.bloxbean.cardano.yaci.core.model.Block;
import com.bloxbean.cardano.yaci.core.model.BlockHeader;
import com.bloxbean.cardano.yaci.core.model.Era;
import com.bloxbean.cardano.yaci.core.model.HeaderBody;
import com.bloxbean.cardano.yaci.core.model.serializers.TransactionBodySerializer;
import com.bloxbean.cardano.client.common.cbor.CborSpan;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import com.bloxbean.cardano.yaci.helper.listener.TransactionListBuilder;
import com.bloxbean.cardano.yaci.store.events.EventMetadata;
import com.bloxbean.cardano.yaci.store.events.TransactionEvent;
import org.springframework.core.io.ClassPathResource;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Events for blocks that hold one transaction applied on the Musashi testnet, saved in nested-transaction/.
 */
final class MusashiTransactions {

    private MusashiTransactions() {
    }

    static TransactionEvent event(String fixture, long blockNumber, long slot, boolean invalid) throws Exception {
        byte[] tx = HexUtil.decodeHexString(new ClassPathResource("nested-transaction/" + fixture + ".hex")
                .getContentAsString(StandardCharsets.US_ASCII).strip());
        var body = TransactionBodySerializer.INSTANCE.read(CborSpan.of(tx).get(0).bytes(),
                com.bloxbean.cardano.client.spec.Era.Dijkstra);
        var block = Block.builder()
                .era(Era.Dijkstra)
                .header(BlockHeader.builder()
                        .headerBody(HeaderBody.builder().blockNumber(blockNumber).slot(slot).build())
                        .build())
                .transactionBodies(List.of(body))
                .invalidTransactions(invalid ? List.of(0) : List.of())
                .build();
        var metadata = EventMetadata.builder().era(Era.Dijkstra).block(blockNumber).slot(slot)
                .blockHash("block" + blockNumber).blockTime(slot).epochNumber(1).noOfTxs(1).build();
        return new TransactionEvent(metadata, TransactionListBuilder.build(block));
    }
}
