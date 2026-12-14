package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.model;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class AssetPositionsTest {
    @Test
    void lovelaceFirst() {
        assertThat(AssetPositions.of("[{\"unit\":\"lovelace\"},{\"unit\":\"a\"},{\"unit\":\"b\"}]"))
                .isEqualTo(Map.of("a", 1, "b", 2));
    }

    @Test
    void lovelaceLast() {
        assertThat(AssetPositions.of("[{\"unit\":\"a\"},{\"unit\":\"b\"},{\"unit\":\"lovelace\"}]"))
                .isEqualTo(Map.of("a", 1, "b", 2));
    }

    @Test
    void lovelaceInTheMiddleIsSkippedWithoutGap() {
        assertThat(AssetPositions.of("[{\"unit\":\"a\"},{\"unit\":\"lovelace\"},{\"unit\":\"b\"}]"))
                .isEqualTo(Map.of("a", 1, "b", 2));
    }

    @Test
    void duplicateUnitKeepsFirstPosition() {
        assertThat(AssetPositions.of("[{\"unit\":\"a\"},{\"unit\":\"b\"},{\"unit\":\"a\"}]"))
                .containsEntry("a", 1).containsEntry("b", 2);
    }

    @Test
    void emptyAndNull() {
        assertThat(AssetPositions.of("[]")).isEmpty();
        assertThat(AssetPositions.of(null)).isEmpty();
    }
}
