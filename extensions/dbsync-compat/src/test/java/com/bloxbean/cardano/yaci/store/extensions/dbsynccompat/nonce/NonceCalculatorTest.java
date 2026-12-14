package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.nonce;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NonceCalculatorTest {

    private static final HexFormat HEX = HexFormat.of();
    private static Map<Integer, List<BlockVrf>> blocks;
    private static Map<Integer, String> golden;

    private final NonceCalculator calculator = PreviewNonceFixture.calculator();

    @BeforeAll
    static void load() {
        blocks = PreviewNonceFixture.blocksByEpoch();
        golden = PreviewNonceFixture.golden();
    }

    /** Every nonce of preview epochs 0-9, across the TPraos to Praos switch at epoch 3, equals db-sync's. */
    @Test
    void matchesPreviewDbSync() {
        assertThat(blocks.keySet()).containsExactly(0, 1, 2, 3, 4, 5, 6, 7, 8);
        assertThat(golden.keySet()).containsExactly(0, 1, 2, 3, 4, 5, 6, 7, 8, 9);

        NonceState state = NonceCalculator.genesis(PreviewNonceFixture.genesis(), 0);
        assertThat(hex(state.nonce())).as("epoch 0").isEqualTo(golden.get(0));
        for (int epoch = 0; epoch <= 8; epoch++) {
            state = calculator.next(state, blocks.get(epoch), null);
            assertThat(state.epoch()).isEqualTo(epoch + 1);
            assertThat(hex(state.nonce())).as("epoch " + (epoch + 1)).isEqualTo(golden.get(epoch + 1));
        }
    }

    @Test
    void genesisNonceIsGenesisFileHash() {
        NonceState preview = NonceCalculator.genesis(PreviewNonceFixture.genesis(), 0);

        assertThat(hex(preview.nonce())).isEqualTo("363498d1024f84bb39d3fa9593ce391483cb40d479b87233f868d6e57c3a400d");
        assertThat(preview.epoch()).isZero();
        assertThat(preview.evolving()).isEqualTo(preview.nonce());
        assertThat(preview.candidate()).isEqualTo(preview.nonce());
        assertThat(preview.lab()).isNull();

        // a chain that starts in Byron gets the same rule at its first Shelley epoch
        byte[] file = "{\"networkMagic\":1}".getBytes();
        NonceState byronStart = NonceCalculator.genesis(file, 208);
        assertThat(byronStart.epoch()).isEqualTo(208);
        assertThat(byronStart.nonce()).isEqualTo(Blake2bUtil.blake2bHash256(file));
    }

    /** Resuming from a stored state gives the same result as running on from genesis. */
    @Test
    void resumesFromAnyStoredState() {
        NonceState state = NonceCalculator.genesis(PreviewNonceFixture.genesis(), 0);
        for (int epoch = 0; epoch <= 4; epoch++) {
            state = calculator.next(state, blocks.get(epoch), null);
        }
        NonceState stored = new NonceState(state.epoch(), state.nonce().clone(), state.evolving().clone(),
                state.candidate().clone(), state.lab().clone());

        assertThat(hex(calculator.next(stored, blocks.get(5), null).nonce())).isEqualTo(golden.get(6));
    }

    /** Extra entropy is combined last: nonce = (candidate ⭒ lab) ⭒ extra entropy. */
    @Test
    void extraEntropyIsCombinedLast() {
        NonceState genesis = NonceCalculator.genesis(PreviewNonceFixture.genesis(), 0);
        byte[] entropy = HEX.parseHex("d982e06fd33e7440b43cefad529b7ecafbaa255e38178ad4189a37e4ce9bf1fa");

        NonceState without = calculator.next(genesis, blocks.get(0), null);
        NonceState with = calculator.next(genesis, blocks.get(0), entropy);

        assertThat(with.nonce()).isEqualTo(Blake2bUtil.blake2bHash256(concat(without.nonce(), entropy)));
        assertThat(with.evolving()).isEqualTo(without.evolving());
        assertThat(with.candidate()).isEqualTo(without.candidate());
        assertThat(with.lab()).isEqualTo(without.lab());
    }

    /** The candidate freezes at floor(3k/f) slots before the next epoch up to Babbage, ceiling(4k/f) from Conway. */
    @Test
    void stabilityWindowDependsOnEra() {
        NonceState genesis = NonceCalculator.genesis(PreviewNonceFixture.genesis(), 0);
        // 86400 - 56400 = 30000 slots before the next epoch: inside 4k/f (34560), outside 3k/f (25920)
        byte[] vrf = HEX.parseHex("ab".repeat(64));
        NonceState babbage = calculator.next(genesis, List.of(new BlockVrf(56400, 56400, 6, "cd".repeat(32), vrf)), null);
        NonceState conway = calculator.next(genesis, List.of(new BlockVrf(56400, 56400, 7, "cd".repeat(32), vrf)), null);

        assertThat(babbage.candidate()).isEqualTo(babbage.evolving()).isNotEqualTo(genesis.candidate());
        assertThat(conway.candidate()).isEqualTo(genesis.candidate());
        assertThat(conway.evolving()).isEqualTo(babbage.evolving());
        assertThat(conway.lab()).isEqualTo(HEX.parseHex("cd".repeat(32)));
    }

    /** Byron blocks and blocks without a VRF output contribute nothing, not even the previous-hash nonce. */
    @Test
    void blocksWithoutVrfContributeNothing() {
        NonceState genesis = NonceCalculator.genesis(PreviewNonceFixture.genesis(), 0);
        NonceState next = calculator.next(genesis, List.of(
                new BlockVrf(10, 10, 1, "aa".repeat(32), HEX.parseHex("ab".repeat(64))),
                new BlockVrf(20, 20, 6, "bb".repeat(32), null)), null);

        assertThat(next.evolving()).isEqualTo(genesis.evolving());
        assertThat(next.candidate()).isEqualTo(genesis.candidate());
        assertThat(next.lab()).isNull();
        assertThat(next.nonce()).isEqualTo(genesis.candidate());
    }

    @Test
    void parsesYaciExtraEntropy() {
        assertThat(NonceCalculator.extraEntropy(null)).isNull();
        assertThat(NonceCalculator.extraEntropy(" ")).isNull();
        assertThat(NonceCalculator.extraEntropy("0,")).isNull();
        assertThat(NonceCalculator.extraEntropy("1,d982e06fd33e7440b43cefad529b7ecafbaa255e38178ad4189a37e4ce9bf1fa"))
                .isEqualTo(HEX.parseHex("d982e06fd33e7440b43cefad529b7ecafbaa255e38178ad4189a37e4ce9bf1fa"));
        assertThatThrownBy(() -> NonceCalculator.extraEntropy("1,abcd")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> NonceCalculator.extraEntropy("2,00")).isInstanceOf(IllegalArgumentException.class);
    }

    private static String hex(byte[] b) {
        return b == null ? null : HEX.formatHex(b);
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] c = new byte[a.length + b.length];
        System.arraycopy(a, 0, c, 0, a.length);
        System.arraycopy(b, 0, c, a.length, b.length);
        return c;
    }
}
