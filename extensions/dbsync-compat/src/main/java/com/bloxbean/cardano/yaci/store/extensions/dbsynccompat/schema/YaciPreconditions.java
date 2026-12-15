package com.bloxbean.cardano.yaci.store.extensions.dbsynccompat.schema;

import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;

/**
 * Checks that yaci-store's tables hold no row the views and the worker cannot place. Every synthesized id takes
 * tx_index from yaci's {@code transaction} row, and a datum's first-seen slot is the slot of the transaction that
 * created it, so yaci's sparse columns ({@code address_utxo.tx_index}, {@code transaction_metadata.tx_index},
 * {@code assets.tx_index}, {@code datum.slot}: added with a plain {@code ALTER TABLE}, without a backfill) are never
 * read. What is read must be there:
 * <ul>
 *     <li>{@code transaction.tx_index}, on every row but genesis ({@code block = -1}, which has none by design and keeps
 *     NULL ids): a NULL gives a NULL {@code tx.id}, and consumer joins drop the transaction and its outputs;</li>
 *     <li>{@code datum.created_at_tx}: a datum without it is never found by the datum lookups.</li>
 * </ul>
 * Each check is {@code ... IS NULL LIMIT 1} on the {@code cx_*} index of the column ({@link IndexBuilder}; B-tree
 * indexes hold NULLs), so it needs the indexes to exist.
 */
public class YaciPreconditions {

    /** A non-genesis transaction without tx_index, on cx_tx_id (the tx id expression of the views). */
    static final String TX_INDEX_CHECK = "SELECT 1 FROM transaction WHERE ((block << 36) | (tx_index::bigint << 24)) IS NULL "
            + "AND block IS DISTINCT FROM -1 LIMIT 1";
    /** A datum without its creating transaction, on cx_datum_created_at_tx. */
    static final String DATUM_TX_CHECK = "SELECT 1 FROM datum WHERE created_at_tx IS NULL LIMIT 1";

    private final JdbcTemplate jdbc;

    /**
     * Creates the check over yaci's data source.
     *
     * @param dataSource yaci's data source; its current schema holds the tables checked
     */
    public YaciPreconditions(DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
    }

    /**
     * Fails when yaci's {@code transaction.tx_index} or {@code datum.created_at_tx} is NULL on a row that must have it.
     *
     * @throws IllegalStateException naming the first table and column with NULLs, and the remedy
     */
    public void require() {
        if (hasRow(TX_INDEX_CHECK)) {
            throw new IllegalStateException("yaci-store's transaction.tx_index is NULL on some rows outside genesis (yaci-store "
                    + "writes it on every other transaction): the db-sync views would give them NULL ids. Fill it (yaci-store's "
                    + "tx_index backfill, or a re-sync); the worker advances nothing until then and checks again on its "
                    + "retry backoff");
        }
        if (hasRow(DATUM_TX_CHECK)) {
            throw new IllegalStateException("yaci-store's datum.created_at_tx is NULL on some rows: their CBOR would never "
                    + "reach the datum table. yaci-store always writes it, so these rows came from elsewhere: re-sync "
                    + "yaci-store's script store (or fill the column); the worker advances nothing until then and checks "
                    + "again on its retry backoff");
        }
    }

    private boolean hasRow(String sql) {
        return !jdbc.queryForList(sql, Integer.class).isEmpty();
    }
}
