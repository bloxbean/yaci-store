package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat;

import org.springframework.jdbc.core.JdbcTemplate;

/**
 * yaci-store added {@code address_utxo.tx_index}, {@code transaction_metadata.tx_index}, {@code assets.tx_index} and
 * {@code datum.slot} with a plain {@code ALTER TABLE} and no backfill: on an install synced before, the older rows
 * hold NULLs there. The extension must not read them; tests run with them NULL to prove it.
 */
public final class YaciSparseColumns {

    private YaciSparseColumns() {
    }

    /** NULLs every sparse column on every row, as on a database synced before yaci added them. */
    public static void nullOut(JdbcTemplate jdbc) {
        jdbc.update("update address_utxo set tx_index = null");
        jdbc.update("update transaction_metadata set tx_index = null");
        jdbc.update("update assets set tx_index = null");
        jdbc.update("update datum set slot = null");
    }
}
