package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.model;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class IdsTest {
    @Test
    void txIdIsBlockShifted() {
        assertThat(Ids.txId(4466612, 0)).isEqualTo(4466612L << 36);
        assertThat(Ids.txId(1, 5)).isEqualTo((1L << 36) | (5L << 24));
    }

    @Test
    void txOutIdPacksTxAndOutputIndex() {
        assertThat(Ids.txOutId(1, 2, 3)).isEqualTo((1L << 36) | (2L << 24) | (3L << 12));
    }

    @Test
    void maTxOutIdAddsPosition() {
        long txOut = Ids.txOutId(1, 2, 3);
        assertThat(Ids.maTxOutId(txOut, 7)).isEqualTo(txOut | 7);
    }
}
