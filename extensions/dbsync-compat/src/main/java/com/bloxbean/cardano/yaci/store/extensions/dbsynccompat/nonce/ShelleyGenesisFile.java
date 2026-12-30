package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.nonce;

import com.bloxbean.cardano.yaci.store.common.config.StoreProperties;
import org.springframework.core.io.ResourceLoader;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The bytes of the Shelley genesis file, found as yaci finds it: yaci's {@code store.cardano.shelley-genesis-file}
 * (a path, or a {@code classpath:} location), else yaci's bundled file of the network named by
 * {@code store.cardano.protocol-magic} (mainnet, preprod, preview, sanchonet). The module reads it lazily, at the first
 * epoch nonce, so a network without a file fails that batch (the worker retries) rather than yaci's startup.
 */
public final class ShelleyGenesisFile {

    private ShelleyGenesisFile() {
    }

    /**
     * Reads the Shelley genesis file.
     *
     * @param storeProperties yaci's store properties: the configured file location and the protocol magic
     * @param resourceLoader  resolves a configured {@code classpath:} location
     * @return the file's bytes
     * @throws java.io.UncheckedIOException if the file cannot be read
     * @throws IllegalStateException        if no file is configured and none is bundled for the protocol magic
     */
    public static byte[] read(StoreProperties storeProperties, ResourceLoader resourceLoader) {
        String configured = storeProperties.getShelleyGenesisFile();
        try {
            if (configured != null && !configured.isBlank()) {
                if (configured.startsWith("classpath:")) {
                    try (InputStream in = resourceLoader.getResource(configured).getInputStream()) {
                        return in.readAllBytes();
                    }
                }
                return Files.readAllBytes(Path.of(configured));
            }
            String resource = "store/networks/" + network(storeProperties.getProtocolMagic()) + "/shelley-genesis.json";
            try (InputStream in = ShelleyGenesisFile.class.getClassLoader().getResourceAsStream(resource)) {
                if (in == null) {
                    throw new IllegalStateException("yaci's bundled Shelley genesis file " + resource + " is not on the classpath");
                }
                return in.readAllBytes();
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read the Shelley genesis file " + configured, e);
        }
    }

    private static String network(long protocolMagic) {
        if (protocolMagic == 764824073L) return "mainnet";
        if (protocolMagic == 1L) return "preprod";
        if (protocolMagic == 2L) return "preview";
        if (protocolMagic == 4L) return "sanchonet";
        throw new IllegalStateException("no bundled Shelley genesis file for protocol magic " + protocolMagic
                + ": set store.cardano.shelley-genesis-file");
    }
}
