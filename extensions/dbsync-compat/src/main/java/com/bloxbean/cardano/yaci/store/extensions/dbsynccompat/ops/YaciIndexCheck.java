package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.ops;

import lombok.extern.slf4j.Slf4j;

import javax.sql.DataSource;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * Whether yaci's indexes {@link #INDEXES} exist (and are valid) in yaci's schema, the datasource's current schema.
 * yaci ships them in its {@code create-index.sql}, not in a migration, so an install can lack them; the extension does
 * not build them. The watch-list backfill and the address lookups need {@code idx_address_utxo_owner_addr}; the
 * consumer's bounds, registration and asset queries {@code idx_transaction_block}; tx_metadata by tx_id
 * {@code idx_txn_metadata_tx_hash}.
 *
 * <p>The answer is cached: a complete set is looked up again after {@code presentRecheck}, an incomplete or unknown one
 * after {@code missingRecheck}, so an index an operator creates is noticed soon and no health call queries the
 * catalog by itself.
 */
@Slf4j
public class YaciIndexCheck {

    /** Names of the yaci-store indexes the extension relies on and does not build. */
    public static final List<String> INDEXES =
            List.of("idx_address_utxo_owner_addr", "idx_transaction_block", "idx_txn_metadata_tx_hash");

    /** Outcome of looking up {@link #INDEXES}. */
    public enum IndexState {
        /** Every index exists. */
        PRESENT,
        /** At least one is missing. */
        MISSING,
        /** The catalog could not be read. */
        UNKNOWN
    }

    /**
     * The result of one catalog lookup.
     *
     * @param state   whether every index exists, some are missing, or the catalog could not be read
     * @param missing the missing indexes, in {@link #INDEXES} order; empty unless {@code MISSING}
     */
    public record Reading(IndexState state, List<String> missing) {
        /** Keeps an immutable copy of {@code missing}. */
        public Reading {
            missing = List.copyOf(missing);
        }
    }

    private final DataSource dataSource;
    private final long presentRecheckNanos;
    private final long missingRecheckNanos;
    private final LongSupplier nanoTime;

    private Reading cached;   // guarded by this
    private long checkedAt;   // guarded by this

    /**
     * Creates a check that looks up a complete set again after 10 minutes and an incomplete or unknown one after 1 minute.
     *
     * @param dataSource yaci's data source; its current schema is searched
     */
    public YaciIndexCheck(DataSource dataSource) {
        this(dataSource, Duration.ofMinutes(10), Duration.ofMinutes(1), System::nanoTime);
    }

    YaciIndexCheck(DataSource dataSource, Duration presentRecheck, Duration missingRecheck, LongSupplier nanoTime) {
        this.dataSource = dataSource;
        this.presentRecheckNanos = presentRecheck.toNanos();
        this.missingRecheckNanos = missingRecheck.toNanos();
        this.nanoTime = nanoTime;
    }

    /**
     * Returns the cached lookup, querying the catalog only when it has expired.
     *
     * @return the reading; {@code UNKNOWN} (not an exception) when the catalog could not be read
     */
    public synchronized Reading read() {
        long now = nanoTime.getAsLong();
        long ttl = cached != null && cached.state() == IndexState.PRESENT ? presentRecheckNanos : missingRecheckNanos;
        if (cached == null || now - checkedAt >= ttl) {
            cached = lookUp();
            checkedAt = now;
        }
        return cached;
    }

    private Reading lookUp() {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("""
                     select ic.relname from pg_index i
                     join pg_class ic on ic.oid = i.indexrelid
                     join pg_namespace n on n.oid = ic.relnamespace
                     where n.nspname = current_schema() and ic.relname = any (?) and i.indisvalid""")) {
            Array names = c.createArrayOf("text", INDEXES.toArray());
            ps.setArray(1, names);
            List<String> present = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    present.add(rs.getString(1));
                }
            }
            List<String> missing = INDEXES.stream().filter(name -> !present.contains(name)).toList();
            if (missing.isEmpty()) {
                return new Reading(IndexState.PRESENT, List.of());
            }
            log.warn("dbsync-compat: yaci-store's indexes {} are missing; create them with yaci-store's create-index.sql",
                    missing);
            return new Reading(IndexState.MISSING, missing);
        } catch (Throwable t) {
            log.warn("dbsync-compat: could not look up yaci-store's indexes {}: {}", INDEXES, t.toString());
            return new Reading(IndexState.UNKNOWN, List.of());
        }
    }
}
