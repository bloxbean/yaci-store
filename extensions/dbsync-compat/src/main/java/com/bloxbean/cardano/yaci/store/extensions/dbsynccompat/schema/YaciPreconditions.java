package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema;

import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.util.List;

/**
 * Checks that yaci-store's tables hold no row the views cannot give an id to. yaci-store added
 * {@code address_utxo.tx_index}, {@code transaction.tx_index}, {@code transaction_metadata.tx_index} and
 * {@code datum.slot} with a plain {@code ALTER TABLE}, without a backfill: on a database synced before, those rows
 * have NULLs, and the views would compute NULL {@code tx.id}, {@code tx_out.id}, {@code tx_metadata.tx_id} (consumer
 * joins then silently drop the rows) or hide a by-hash datum's CBOR.
 *
 * <p>Each tx_index check is {@code ... WHERE <the cx_* index expression> IS NULL LIMIT 1}, which reads the
 * {@code cx_*} expression index the views use (B-tree indexes hold NULLs), so it needs the indexes
 * ({@link IndexBuilder}) to exist; the datum check reads yaci-store's {@code idx_datum_slot}. {@code assets.tx_index}
 * is not checked: no index covers it, and it only orders mints within one block (the {@code multi_asset} ids).
 */
public class YaciPreconditions {

    /** The tx id expression of the views and of the {@code cx_*} indexes on these tables. */
    private static final String TX_ID = "((block << 36) | (tx_index::bigint << 24))";
    private static final List<String> TX_INDEX_TABLES = List.of("address_utxo", "transaction", "transaction_metadata");

    private final JdbcTemplate jdbc;

    public YaciPreconditions(DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
    }

    /**
     * @throws IllegalStateException naming the first table and column with NULLs, and the remedy
     */
    public void require() {
        for (String table : TX_INDEX_TABLES) {
            if (hasRow(txIndexCheck(table))) {
                throw new IllegalStateException("yaci-store's " + table + ".tx_index is NULL on some rows (synced before "
                        + "yaci-store added the column, which it does not backfill): the db-sync views would give them "
                        + "NULL ids. Run yaci-store's tx_index backfill; the worker advances nothing until then and checks "
                        + "again on its retry backoff");
            }
        }
        if (hasRow("SELECT 1 FROM datum WHERE slot IS NULL LIMIT 1")) {
            throw new IllegalStateException("yaci-store's datum.slot is NULL on some rows (synced before yaci-store added "
                    + "the column, which it does not backfill): their CBOR would never reach the datum table. Run "
                    + "yaci-store's datum slot backfill; the worker advances nothing until then and checks again on its "
                    + "retry backoff");
        }
    }

    /** The NULL check of {@code table}'s tx_index, on its {@code cx_*} expression index. */
    static String txIndexCheck(String table) {
        return "SELECT 1 FROM " + table + " WHERE " + TX_ID + " IS NULL LIMIT 1";
    }

    private boolean hasRow(String sql) {
        return !jdbc.queryForList(sql, Integer.class).isEmpty();
    }
}
