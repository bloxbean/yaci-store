package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.ops;

import lombok.extern.slf4j.Slf4j;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.function.LongSupplier;

/**
 * Whether yaci's {@value #INDEX} exists (and is valid) in yaci's schema, the datasource's current schema. yaci ships
 * it in its {@code create-index.sql}, not in a migration, so an install can lack it; the watch-list backfill and the
 * address lookups need it. The extension does not build it.
 *
 * <p>The answer is cached: a present index is looked up again after {@code presentRecheck}, a missing or unknown one
 * after {@code missingRecheck}, so an index an operator creates is noticed soon and no health call queries the
 * catalog by itself.
 */
@Slf4j
public class OwnerAddrIndexCheck {

    public static final String INDEX = "idx_address_utxo_owner_addr";

    public enum IndexState {
        PRESENT,
        MISSING,
        /** The catalog could not be read. */
        UNKNOWN
    }

    private final DataSource dataSource;
    private final long presentRecheckNanos;
    private final long missingRecheckNanos;
    private final LongSupplier nanoTime;

    private IndexState cached; // guarded by this
    private long checkedAt;    // guarded by this

    public OwnerAddrIndexCheck(DataSource dataSource) {
        this(dataSource, Duration.ofMinutes(10), Duration.ofMinutes(1), System::nanoTime);
    }

    OwnerAddrIndexCheck(DataSource dataSource, Duration presentRecheck, Duration missingRecheck, LongSupplier nanoTime) {
        this.dataSource = dataSource;
        this.presentRecheckNanos = presentRecheck.toNanos();
        this.missingRecheckNanos = missingRecheck.toNanos();
        this.nanoTime = nanoTime;
    }

    public synchronized IndexState state() {
        long now = nanoTime.getAsLong();
        long ttl = cached == IndexState.PRESENT ? presentRecheckNanos : missingRecheckNanos;
        if (cached == null || now - checkedAt >= ttl) {
            cached = lookUp();
            checkedAt = now;
        }
        return cached;
    }

    private IndexState lookUp() {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement("""
                     select count(*) from pg_index i
                     join pg_class ic on ic.oid = i.indexrelid
                     join pg_namespace n on n.oid = ic.relnamespace
                     where n.nspname = current_schema() and ic.relname = ? and i.indisvalid""")) {
            ps.setString(1, INDEX);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                IndexState state = rs.getInt(1) > 0 ? IndexState.PRESENT : IndexState.MISSING;
                if (state == IndexState.MISSING) {
                    log.warn("dbsync-compat: yaci-store's index {} is missing; create it with yaci-store's create-index.sql",
                            INDEX);
                }
                return state;
            }
        } catch (Throwable t) {
            log.warn("dbsync-compat: could not look up the index {}: {}", INDEX, t.toString());
            return IndexState.UNKNOWN;
        }
    }
}
