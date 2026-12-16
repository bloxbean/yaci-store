package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.nonce;

import com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema.SchemaInstaller;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Keeps {@code ${schema}.epoch_nonce} current from yaci's {@code block} and {@code epoch_param} tables. Runs inside the
 * caller's transaction ({@link com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.worker.RangeProcessor}'s), on
 * the same data source, so its rows commit or roll back with the batch.
 *
 * <p>The row of epoch E is computed from every block of epoch E-1 and the stored state of epoch E-1's row, and saved
 * with {@code block}/{@code slot} of E's first block: a rollback that deletes rows past the fork point removes exactly
 * the rows whose inputs it changed. With no row yet, the first Shelley epoch's row is the genesis state
 * ({@link NonceCalculator#genesis}), which needs yaci's history to start at the chain start (else it fails); the
 * writer never replays from genesis otherwise.
 *
 * <p>yaci's tables are read unqualified, through the connection's current schema.
 */
@Slf4j
public class NonceWriter {

    private static final HexFormat HEX = HexFormat.of();

    private final JdbcTemplate jdbc;
    private final String schema;
    private final NonceCalculator calculator;
    private final Supplier<byte[]> shelleyGenesisFile;

    /**
     * Creates a writer over a Shelley genesis file that is already in memory.
     *
     * @param dataSource               the data source the caller's transaction runs on
     * @param schema                   schema that holds {@code epoch_nonce}
     * @param calculator               computes the nonce of each epoch
     * @param shelleyGenesisFileBytes  the Shelley genesis file's bytes
     */
    public NonceWriter(DataSource dataSource, String schema, NonceCalculator calculator, byte[] shelleyGenesisFileBytes) {
        this(dataSource, schema, calculator, () -> shelleyGenesisFileBytes);
    }

    /**
     * Creates a writer whose Shelley genesis file is read on demand.
     *
     * @param dataSource         the data source the caller's transaction runs on
     * @param schema             schema that holds {@code epoch_nonce}
     * @param calculator         computes the nonce of each epoch
     * @param shelleyGenesisFile the Shelley genesis file's bytes, read only when the first nonce row is written; it may
     *                           throw (no file for the network), which fails that batch, not the construction
     */
    public NonceWriter(DataSource dataSource, String schema, NonceCalculator calculator, Supplier<byte[]> shelleyGenesisFile) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.schema = schema; // checked at use: a bad name must not fail the application's startup
        this.calculator = calculator;
        this.shelleyGenesisFile = shelleyGenesisFile;
    }

    /**
     * Writes the rows of every epoch up to {@code completedEpoch + 1} that has none yet, each from the row before it.
     * A no-op when that row exists. Every block of {@code completedEpoch} must be in yaci.
     *
     * @param completedEpoch the epoch whose blocks are all in yaci
     * @return rows written
     * @throws IllegalStateException if an epoch before Babbage has no {@code epoch_param} row in yaci yet (its extra
     *                               entropy is part of the nonce); nothing should be committed, the caller retries;
     *                               or if the first row is due and yaci's history does not start at the chain start
     */
    public int writeBoundary(int completedEpoch) {
        SchemaInstaller.requireSafe(schema, "store.dbsync-compat.schema");
        int target = completedEpoch + 1;
        NonceState state = latest();
        if (state != null && state.epoch() >= target) {
            return 0;
        }
        int written = 0;
        if (state == null) {
            List<Integer> firstShelley = jdbc.queryForList(FIRST_SHELLEY_EPOCH, Integer.class);
            if (firstShelley.isEmpty() || firstShelley.get(0) > target) {
                return 0;
            }
            requireHistoryFromChainStart();
            state = NonceCalculator.genesis(shelleyGenesisFile.get(), firstShelley.get(0));
            save(state, firstBlockOf(state.epoch()));
            written++;
        }
        while (state.epoch() < target) {
            int newEpoch = state.epoch() + 1;
            FirstBlock first = firstBlockOf(newEpoch);
            byte[] extraEntropy = first.era() < NonceCalculator.BABBAGE ? extraEntropy(newEpoch) : null;
            state = calculator.next(state, blocksOf(state.epoch()), extraEntropy);
            save(state, first);
            written++;
        }
        log.debug("dbsync-compat: epoch nonce rows written up to epoch {} ({} new)", target, written);
        return written;
    }

    /**
     * The first epoch whose blocks are Shelley or later. A skip scan over the epoch index, one block per epoch (an
     * epoch's blocks share its era: hard forks happen at epoch boundaries), so it reads one row per Byron epoch, not
     * every Byron block, which "era >= 2 ORDER BY number LIMIT 1" would walk.
     */
    static final String FIRST_SHELLEY_EPOCH = "WITH RECURSIVE e (epoch, era) AS ("
            + "  (SELECT epoch, era FROM block WHERE epoch IS NOT NULL ORDER BY epoch LIMIT 1) "
            + "  UNION ALL "
            + "  SELECT n.epoch, n.era FROM e "
            + "  CROSS JOIN LATERAL (SELECT b.epoch, b.era FROM block b WHERE b.epoch > e.epoch ORDER BY b.epoch LIMIT 1) n "
            + "  WHERE coalesce(e.era, 0) < 2) "
            + "SELECT epoch FROM e WHERE era >= 2 LIMIT 1";

    /**
     * The genesis nonce is the first Shelley epoch's, and every later nonce evolves from it over every block since: so
     * yaci's first Shelley block must be the chain's. It is when yaci's lowest block is the chain's first (number 0 or
     * 1) or a Byron block (yaci then has every block from some Byron block on, so every Shelley block). One indexed read,
     * only before the first row is written. (Byron epoch boundary blocks share a number with a main block; both are
     * Byron, so either answers.)
     */
    private void requireHistoryFromChainStart() {
        List<Map<String, Object>> lowest = jdbc.queryForList("SELECT number, era FROM block ORDER BY number LIMIT 1");
        if (lowest.isEmpty()) {
            return;
        }
        long number = ((Number) lowest.get(0).get("number")).longValue();
        Number era = (Number) lowest.get(0).get("era");
        if (number > 1 && era != null && era.intValue() >= 2) {
            throw new IllegalStateException("yaci's block history starts at block " + number + " (era " + era
                    + "), not at the chain start: the epoch nonce evolves from the Shelley genesis over every block since, "
                    + "so it cannot be computed. epoch_nonce needs yaci-store synced from genesis "
                    + "(store.cardano.sync-start-slot unset)");
        }
    }

    private NonceState latest() {
        List<NonceState> rows = jdbc.query("SELECT epoch, nonce, evolving_nonce, candidate_nonce, lab_nonce FROM "
                        + schema + ".epoch_nonce ORDER BY epoch DESC LIMIT 1",
                (rs, i) -> new NonceState(rs.getInt("epoch"), rs.getBytes("nonce"), rs.getBytes("evolving_nonce"),
                        rs.getBytes("candidate_nonce"), rs.getBytes("lab_nonce")));
        return rows.isEmpty() ? null : rows.get(0);
    }

    private List<BlockVrf> blocksOf(int epoch) {
        return jdbc.query("SELECT slot, epoch_slot, era, prev_hash, "
                        + "       coalesce(vrf_result ->> 'output', nonce_vrf ->> 'output') AS vrf "
                        + "FROM block WHERE epoch = ? ORDER BY slot",
                (rs, i) -> {
                    int era = rs.getInt("era");
                    long slot = rs.getLong("slot");
                    Number epochSlot = (Number) rs.getObject("epoch_slot");
                    if (epochSlot == null && era >= 2) {
                        throw new IllegalStateException("yaci block at slot " + slot + " has no epoch_slot");
                    }
                    String vrf = rs.getString("vrf");
                    return new BlockVrf(slot, epochSlot == null ? 0 : epochSlot.longValue(), era, rs.getString("prev_hash"),
                            vrf == null || vrf.isEmpty() ? null : HEX.parseHex(vrf));
                }, epoch);
    }

    /**
     * The first block of {@code epoch}, or of the first epoch after it that has blocks. The epoch's blocks are read
     * through the epoch index (the materialized CTE): "epoch = x ORDER BY slot LIMIT 1" alone lets PostgreSQL walk the
     * slot index from genesis and filter on the epoch.
     */
    private FirstBlock firstBlockOf(int epoch) {
        List<FirstBlock> rows = jdbc.query("WITH e AS MATERIALIZED (SELECT number, slot, era FROM block "
                        + "  WHERE epoch = (SELECT min(epoch) FROM block WHERE epoch >= ?)) "
                        + "SELECT number, slot, era FROM e ORDER BY slot LIMIT 1",
                (rs, i) -> new FirstBlock(rs.getLong("number"), rs.getLong("slot"), rs.getInt("era")), epoch);
        if (rows.isEmpty()) {
            throw new IllegalStateException("yaci has no block in epoch " + epoch + " or later");
        }
        return rows.get(0);
    }

    private byte[] extraEntropy(int epoch) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT params ->> 'extra_entropy' AS extra_entropy FROM epoch_param WHERE epoch = ?", epoch);
        if (rows.isEmpty()) {
            throw new IllegalStateException("yaci has no epoch_param row for epoch " + epoch
                    + " yet; its extra entropy is part of the epoch nonce");
        }
        return NonceCalculator.extraEntropy((String) rows.get(0).get("extra_entropy"));
    }

    private void save(NonceState s, FirstBlock first) {
        jdbc.update("INSERT INTO " + schema + ".epoch_nonce "
                        + "(epoch, nonce, evolving_nonce, candidate_nonce, lab_nonce, slot, block) VALUES (?, ?, ?, ?, ?, ?, ?) "
                        + "ON CONFLICT (epoch) DO UPDATE SET nonce = EXCLUDED.nonce, evolving_nonce = EXCLUDED.evolving_nonce, "
                        + "candidate_nonce = EXCLUDED.candidate_nonce, lab_nonce = EXCLUDED.lab_nonce, "
                        + "slot = EXCLUDED.slot, block = EXCLUDED.block",
                s.epoch(), s.nonce(), s.evolving(), s.candidate(), s.lab(), first.slot(), first.number());
    }

    private record FirstBlock(long number, long slot, int era) {
    }
}
