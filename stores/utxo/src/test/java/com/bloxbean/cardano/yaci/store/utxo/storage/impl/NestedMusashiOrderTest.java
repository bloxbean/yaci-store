package com.bloxbean.cardano.yaci.store.utxo.storage.impl;

import com.bloxbean.cardano.client.common.cbor.CborSpan;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.yaci.core.model.Amount;
import com.bloxbean.cardano.yaci.core.model.TransactionBody;
import com.bloxbean.cardano.yaci.core.model.serializers.TransactionBodySerializer;
import com.bloxbean.cardano.yaci.core.util.HexUtil;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import java.math.BigInteger;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/** ADR 0013. The first transaction in Musashi w51 block 4,569 was applied at slot 94,153. */
class NestedMusashiOrderTest {
    @Test
    void childrenWithoutOutputsKeepTheirPositionAndTheirOwnSpend() throws Exception {
        var resource = new ClassPathResource("nested-transaction/musashi-w51-4569.hex");
        var bytes = HexUtil.decodeHexString(resource.getContentAsString(US_ASCII).strip());
        var parent = TransactionBodySerializer.INSTANCE.read(CborSpan.of(bytes).get(0).bytes(), Era.Dijkstra);
        assertThat(parent.getTxHash()).isEqualTo("abf206709959e60269c51adcd6507b81d7fc0341b6f9808f2a36a6181695ecbf");
        assertThat(parent.getFee()).isEqualTo(BigInteger.valueOf(1_364_452));

        var children = parent.getSubTransactions().stream().map(sub -> sub.getBody()).toList();
        // Encoded order differs from both hash order and the order inferred from outputs.
        assertThat(children).extracting(TransactionBody::getTxHash).containsExactly(
                "3c9d2aa9a5223329985ff10d8845cc2941675c926f97e625bf507a6303fcc359",
                "966f765cdb6b3324c0ad2d767ae8a63416bef7468c064b0eeb1de9329b13f17f",
                "571f4311d731c71ec21809096d6cef1d3cb8262bc617fa2e240722f614a61d9e");
        assertThat(children).allSatisfy(child -> {
            assertThat(child.getInputs()).hasSize(1);
            assertThat(child.getFee()).isNull();
        });
        assertThat(children).flatExtracting(TransactionBody::getInputs)
                .extracting(input -> input.getTransactionId() + "#" + input.getIndex()).containsExactly(
                        "bd4cc655a162ce1db396319108c5440adddf76dad20d8259f5df3544c5bc662d#6",
                        "50c06507aed4016fb84d69c3785e7efbf21a5475b324a337dca7fad7e1acdf05#5",
                        "d69087bb8e1d24de1ebd6fa2125c089d243fd027802a07dacdd2927dbc1a52f6#0");
        assertThat(children).extracting(body -> body.getOutputs().size()).containsExactly(0, 1, 0);
        assertThat(children.get(1).getOutputs().get(0).getAmounts())
                .extracting(Amount::getUnit, Amount::getQuantity)
                .containsExactlyInAnyOrder(tuple("lovelace", BigInteger.valueOf(2_500_000)),
                        tuple("09169bb6f5ff5b246d65d65935b2222cc53b5e677d7ed22771878972.53545257",
                                BigInteger.valueOf(366_164)));
    }
}
