package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.nonce;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.yaci.store.common.config.StoreProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.DefaultResourceLoader;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ShelleyGenesisFileTest {

    private static final String PREVIEW_GENESIS_HASH = "363498d1024f84bb39d3fa9593ce391483cb40d479b87233f868d6e57c3a400d";

    @Test
    void readsYacisConfiguredFile(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("shelley-genesis.json");
        Files.write(file, PreviewNonceFixture.genesis());
        StoreProperties props = new StoreProperties();
        props.setShelleyGenesisFile(file.toString());

        assertThat(hash(ShelleyGenesisFile.read(props, new DefaultResourceLoader()))).isEqualTo(PREVIEW_GENESIS_HASH);
    }

    @Test
    void readsAClasspathLocation() {
        StoreProperties props = new StoreProperties();
        props.setShelleyGenesisFile("classpath:nonce/preview-shelley-genesis.json");

        assertThat(hash(ShelleyGenesisFile.read(props, new DefaultResourceLoader()))).isEqualTo(PREVIEW_GENESIS_HASH);
    }

    /** Without a configured file, yaci's bundled genesis of the network named by the protocol magic. */
    @Test
    void fallsBackToYacisBundledNetworkFile() {
        StoreProperties props = new StoreProperties();
        props.setProtocolMagic(2);

        assertThat(hash(ShelleyGenesisFile.read(props, new DefaultResourceLoader()))).isEqualTo(PREVIEW_GENESIS_HASH);
    }

    /** Sanchonet (magic 4) has a bundled file in yaci too. */
    @Test
    void fallsBackToYacisBundledSanchonetFile() throws Exception {
        StoreProperties props = new StoreProperties();
        props.setProtocolMagic(4);

        byte[] bundled;
        try (var in = getClass().getClassLoader().getResourceAsStream("store/networks/sanchonet/shelley-genesis.json")) {
            bundled = in.readAllBytes();
        }
        assertThat(ShelleyGenesisFile.read(props, new DefaultResourceLoader())).isEqualTo(bundled);
    }

    @Test
    void unknownNetworkWithoutAFileFails() {
        StoreProperties props = new StoreProperties();
        props.setProtocolMagic(42);

        assertThatThrownBy(() -> ShelleyGenesisFile.read(props, new DefaultResourceLoader()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("store.cardano.shelley-genesis-file");
    }

    private static String hash(byte[] bytes) {
        return HexFormat.of().formatHex(Blake2bUtil.blake2bHash256(bytes));
    }
}
