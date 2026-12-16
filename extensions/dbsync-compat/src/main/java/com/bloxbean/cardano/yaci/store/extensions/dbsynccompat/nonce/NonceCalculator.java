package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.nonce;

import com.bloxbean.cardano.client.crypto.Blake2bUtil;

import java.util.HexFormat;
import java.util.List;

/**
 * The epoch nonce, from the VRF outputs of the blocks of the epoch before it. Pure: no storage.
 *
 * <p>The same algorithm as yaci's {@code aggregates/epoch-nonce} module ({@code EpochNonceService}, described in its
 * {@code EPOCH_NONCE_ALGORITHM.md}), which this extension cannot call because that service reads and writes its own
 * storage. Proved equal to db-sync's {@code epoch_param.nonce} on preview, preprod and mainnet.
 *
 * <ul>
 *   <li>Per block with a VRF output: {@code evolving = evolving ⭒ eta}, where {@code eta = Blake2b(vrf)} up to Alonzo
 *       (TPraos) and {@code Blake2b(Blake2b("N" || vrf))} from Babbage (Praos). While the block is more than the
 *       stability window before the next epoch, {@code candidate = evolving}. The block's previous hash becomes the
 *       running "last applied block" nonce.</li>
 *   <li>The stability window is {@code floor(3k/f)} up to Babbage and {@code ceiling(4k/f)} from Conway, by the era of
 *       the epoch's first block.</li>
 *   <li>{@code nonce(E+1) = candidate ⭒ lab(E-1) ⭒ extraEntropy(E+1)}, where {@code lab(E-1)} is the previous-hash
 *       nonce of the last block of epoch E-1. Extra entropy exists only up to Alonzo; the caller passes null after.</li>
 * </ul>
 * {@code a ⭒ b = Blake2b(a || b)}, with null (the neutral nonce) as identity. Byron blocks and blocks without a VRF
 * output contribute nothing.
 */
public class NonceCalculator {

    static final int BABBAGE = 6;
    static final int CONWAY = 7;
    private static final int SHELLEY = 2;
    private static final byte[] VRF_NONCE_PREFIX = {(byte) 'N'};

    private final long preConwayStabilityWindow;
    private final long conwayStabilityWindow;
    private final long epochLength;

    /**
     * Creates a calculator with the stability windows and epoch length of one network.
     *
     * @param securityParam    Shelley genesis {@code securityParam} (k)
     * @param activeSlotsCoeff Shelley genesis {@code activeSlotsCoeff} (f)
     * @param epochLength      Shelley genesis {@code epochLength}
     */
    public NonceCalculator(int securityParam, double activeSlotsCoeff, long epochLength) {
        // The same expressions as yaci's EpochNonceConfig and GenesisConfig, so the floating point rounding agrees.
        this.preConwayStabilityWindow = (long) Math.floor((3.0 * securityParam) / activeSlotsCoeff);
        this.conwayStabilityWindow = (long) Math.ceil((4L * securityParam) / activeSlotsCoeff);
        this.epochLength = epochLength;
    }

    /**
     * The state at the first Shelley epoch: its nonce, and the evolving and candidate nonces the next epoch starts
     * from, are all the Blake2b-256 hash of the Shelley genesis file's bytes, as db-sync stores it. This holds on a
     * chain that starts in Shelley (epoch 0) and on one that starts in Byron (at its first Shelley epoch).
     *
     * @param shelleyGenesisFileBytes the Shelley genesis file's bytes, hashed as they are
     * @param firstShelleyEpoch       the epoch number the returned state is for
     * @return the state of {@code firstShelleyEpoch}, with no last-applied-block nonce
     */
    public static NonceState genesis(byte[] shelleyGenesisFileBytes, int firstShelleyEpoch) {
        byte[] hash = Blake2bUtil.blake2bHash256(shelleyGenesisFileBytes);
        return new NonceState(firstShelleyEpoch, hash, hash.clone(), hash.clone(), null);
    }

    /**
     * The state of epoch {@code prev.epoch + 1}.
     *
     * @param prev         state of the completed epoch
     * @param epochBlocks  every block of the completed epoch, in slot order
     * @param extraEntropy extra entropy of the new epoch's protocol parameters, or null (neutral, and always from
     *                     Babbage on)
     * @return the state of the next epoch
     */
    public NonceState next(NonceState prev, List<BlockVrf> epochBlocks, byte[] extraEntropy) {
        byte[] evolving = prev.evolving();
        byte[] candidate = prev.candidate();
        byte[] lab = prev.lab();
        long firstSlotOfNextEpoch = 0;
        long stabilityWindow = 0;
        boolean first = true;

        for (BlockVrf block : epochBlocks) {
            if (block.era() < SHELLEY) {
                continue;
            }
            if (first) {
                firstSlotOfNextEpoch = block.slot() - block.epochSlot() + epochLength;
                stabilityWindow = block.era() >= CONWAY ? conwayStabilityWindow : preConwayStabilityWindow;
                first = false;
            }
            if (block.vrfOutput() == null) {
                continue;
            }
            byte[] eta = block.era() >= BABBAGE
                    ? Blake2bUtil.blake2bHash256(Blake2bUtil.blake2bHash256(concat(VRF_NONCE_PREFIX, block.vrfOutput())))
                    : Blake2bUtil.blake2bHash256(block.vrfOutput());
            evolving = combine(evolving, eta);
            if (block.slot() + stabilityWindow < firstSlotOfNextEpoch) {
                candidate = evolving;
            }
            lab = block.prevHash() == null || block.prevHash().isEmpty() ? null : HexFormat.of().parseHex(block.prevHash());
        }

        byte[] nonce = combine(combine(candidate, prev.lab()), extraEntropy);
        return new NonceState(prev.epoch() + 1, nonce, evolving, candidate, lab);
    }

    /**
     * yaci's stored extra entropy ({@code epoch_param.params.extra_entropy}): {@code "0,"} or empty for the neutral
     * nonce (null), {@code "1,<64 hex>"} for a nonce.
     *
     * @param stored the stored text, or null
     * @return the 32-byte nonce, or null for the neutral nonce
     * @throws IllegalArgumentException for any other value
     */
    public static byte[] extraEntropy(String stored) {
        if (stored == null || stored.isBlank()) {
            return null;
        }
        String[] parts = stored.split(",", 2);
        String tag = parts[0].trim();
        if (tag.equals("0")) {
            return null;
        }
        if (!tag.equals("1") || parts.length < 2) {
            throw new IllegalArgumentException("unsupported extra entropy value: " + stored);
        }
        String hex = parts[1].trim();
        if (hex.startsWith("0x") || hex.startsWith("\\x")) {
            hex = hex.substring(2);
        }
        if (hex.length() != 64) {
            throw new IllegalArgumentException("extra entropy nonce must be 32 bytes: " + stored);
        }
        return HexFormat.of().parseHex(hex);
    }

    /** The ⭒ operator; null is the neutral nonce. */
    private static byte[] combine(byte[] a, byte[] b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return Blake2bUtil.blake2bHash256(concat(a, b));
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] c = new byte[a.length + b.length];
        System.arraycopy(a, 0, c, 0, a.length);
        System.arraycopy(b, 0, c, a.length, b.length);
        return c;
    }
}
