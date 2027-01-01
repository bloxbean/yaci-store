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
import java.nio.charset.StandardCharsets;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/** Fixture checks for ADR 0013. Both transactions were applied on the December 18 Musashi reset. */
class NestedMusashiSpendTest {
    private static final String PARENT = "14df99257037641548be241908daaa551b9ce2ea8e7a516bf7ec59a345e43ec8";
    private static final String CHILD = "d4b4e00590cc052815db3a42caa7cbd009730ac00920146e44a3e2271c1df95d";
    private static final String NEXT_PARENT = "4f7b6908125ccef49d4220639eeec23ab2bf45bc0fcb18ef83e7bde87236aeb0";
    private static final String NEXT_CHILD = "54c0e59eb8f215a64f8face0f936535046da29c0e352b6b47c3ab5ab7aece2cf";
    private static final String POLICY = "09169bb6f5ff5b246d65d65935b2222cc53b5e677d7ed22771878972.";

    @Test
    void theSameAddressReceivesParentChangeAndAnIndependentlySpendableChildOutput() throws Exception {
        var parent = fixture(4978);
        var child = checkPair(parent, PARENT, CHILD, 1_229_663, 923_198_513_506L);
        assertThat(child.getInputs()).hasSize(5);
        assertThat(parent.getInputs()).hasSize(2);
        var change = parent.getOutputs().get(1);
        assertThat(change.getAmounts()).extracting(Amount::getQuantity).containsExactly(BigInteger.valueOf(1_941_470));
        var payment = child.getOutputs().get(0);
        assertThat(payment.getAddress()).isEqualTo(change.getAddress());
        assertThat(payment.getAmounts()).extracting(Amount::getUnit, Amount::getQuantity)
                .containsExactlyInAnyOrder(tuple("lovelace", BigInteger.valueOf(52_467_735)),
                        tuple(POLICY + "424c5542", BigInteger.valueOf(10_000)),
                        tuple(POLICY + "4d4e474f", BigInteger.valueOf(4_846_926)));

        var next = fixture(4980);
        var spender = checkPair(next, NEXT_PARENT, NEXT_CHILD, 1_196_232, 923_195_375_804L);
        assertThat(next.getInputs()).extracting(i -> i.getTransactionId() + "#" + i.getIndex())
                .containsExactlyInAnyOrder(PARENT + "#0", PARENT + "#2");
        assertThat(spender.getInputs()).extracting(i -> i.getTransactionId() + "#" + i.getIndex())
                .containsExactly(CHILD + "#0");
        assertThat(spender.getOutputs().get(0).getAddress()).isEqualTo(payment.getAddress());
    }

    private static TransactionBody checkPair(TransactionBody parent, String parentId, String childId,
                                             long fee, long totalOutput) {
        assertThat(parent.getTxHash()).isEqualTo(parentId);
        assertThat(parent.getSubTransactions()).hasSize(1);
        var child = parent.getSubTransactions().get(0).getBody();
        assertThat(child.getTxHash()).isEqualTo(childId);
        assertThat(child.getOutputs()).hasSize(1);
        assertThat(parent.getFee()).isEqualTo(BigInteger.valueOf(fee));
        assertThat(child.getFee()).isNull();
        var inputs = Stream.of(parent, child).flatMap(body -> body.getInputs().stream())
                .map(i -> i.getTransactionId() + "#" + i.getIndex()).toList();
        assertThat(inputs).doesNotHaveDuplicates();
        var sum = Stream.of(parent, child).flatMap(body -> body.getOutputs().stream())
                .flatMap(output -> output.getAmounts().stream())
                .filter(amount -> "lovelace".equals(amount.getUnit()))
                .map(Amount::getQuantity).reduce(BigInteger.ZERO, BigInteger::add);
        assertThat(sum).isEqualTo(BigInteger.valueOf(totalOutput));
        return child;
    }

    private static TransactionBody fixture(int height) throws Exception {
        var resource = new ClassPathResource("nested-transaction/musashi-w51-" + height + ".hex");
        var bytes = HexUtil.decodeHexString(resource.getContentAsString(StandardCharsets.US_ASCII).strip());
        return TransactionBodySerializer.INSTANCE.read(CborSpan.of(bytes).get(0).bytes(), Era.Dijkstra);
    }
}
