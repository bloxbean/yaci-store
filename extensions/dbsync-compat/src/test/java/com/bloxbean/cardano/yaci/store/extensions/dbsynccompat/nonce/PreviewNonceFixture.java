package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.nonce;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.GZIPInputStream;

/**
 * Preview data exported from yaci and db-sync: the block VRFs of epochs 0-8 (TPraos in 0-2, Praos from 3), db-sync's
 * {@code epoch_param.nonce} for epochs 0-9, and preview's Shelley genesis file. Loaded once per JVM.
 */
public final class PreviewNonceFixture {

    public static final int SECURITY_PARAM = 432;
    public static final double ACTIVE_SLOTS_COEFF = 0.05;
    public static final long EPOCH_LENGTH = 86400;

    /** One row of the export: {@code epoch,slot,number,prev_hash,era,nonce_vrf_output,vrf_result_output}. */
    public record Row(int epoch, long slot, long number, String prevHash, int era, String nonceVrf, String vrfResult) {
        public String vrf() {
            return vrfResult != null ? vrfResult : nonceVrf;
        }

        /** Preview starts in Shelley with a fixed epoch length, so the epoch's first slot is epoch * length. */
        public long epochSlot() {
            return slot - epoch * EPOCH_LENGTH;
        }

        public BlockVrf toBlockVrf() {
            return new BlockVrf(slot, epochSlot(), era, prevHash, vrf() == null ? null : HexFormat.of().parseHex(vrf()));
        }
    }

    private static List<Row> rows;
    private static Map<Integer, String> golden;
    private static byte[] genesis;

    private PreviewNonceFixture() {
    }

    public static synchronized List<Row> rows() {
        if (rows == null) {
            List<Row> list = new ArrayList<>(40_000);
            try (BufferedReader r = reader(new GZIPInputStream(resource("nonce/preview-block-vrf-e0-8.csv.gz")))) {
                r.readLine();
                for (String line; (line = r.readLine()) != null; ) {
                    String[] f = line.split(",", -1);
                    list.add(new Row(Integer.parseInt(f[0]), Long.parseLong(f[1]), Long.parseLong(f[2]), field(f[3]),
                            Integer.parseInt(f[4]), field(f[5]), field(f[6])));
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            rows = List.copyOf(list);
        }
        return rows;
    }

    /** Block VRFs per epoch, in slot order. */
    public static Map<Integer, List<BlockVrf>> blocksByEpoch() {
        Map<Integer, List<BlockVrf>> byEpoch = new TreeMap<>();
        for (Row row : rows()) {
            byEpoch.computeIfAbsent(row.epoch(), e -> new ArrayList<>()).add(row.toBlockVrf());
        }
        return byEpoch;
    }

    /** db-sync's nonce (hex) per epoch. */
    public static synchronized Map<Integer, String> golden() {
        if (golden == null) {
            Map<Integer, String> map = new TreeMap<>();
            try (BufferedReader r = reader(resource("nonce/preview-nonce-golden.csv"))) {
                r.readLine();
                for (String line; (line = r.readLine()) != null; ) {
                    String[] f = line.split(",");
                    map.put(Integer.parseInt(f[0]), f[1]);
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            golden = map;
        }
        return golden;
    }

    public static synchronized byte[] genesis() {
        if (genesis == null) {
            try (InputStream in = resource("nonce/preview-shelley-genesis.json")) {
                genesis = in.readAllBytes();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return genesis.clone();
    }

    public static NonceCalculator calculator() {
        return new NonceCalculator(SECURITY_PARAM, ACTIVE_SLOTS_COEFF, EPOCH_LENGTH);
    }

    private static String field(String raw) {
        String v = raw.startsWith("\"") && raw.endsWith("\"") && raw.length() >= 2 ? raw.substring(1, raw.length() - 1) : raw;
        return v.isEmpty() ? null : v;
    }

    private static BufferedReader reader(InputStream in) {
        return new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
    }

    private static InputStream resource(String name) {
        InputStream in = PreviewNonceFixture.class.getClassLoader().getResourceAsStream(name);
        if (in == null) {
            throw new IllegalStateException("test resource " + name + " not found");
        }
        return in;
    }
}
