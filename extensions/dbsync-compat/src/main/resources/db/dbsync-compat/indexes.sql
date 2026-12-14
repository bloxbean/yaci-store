-- One CREATE INDEX CONCURRENTLY statement per line; ${yaci} is replaced with yaci-store's schema.
-- Run outside any transaction. Every index is prefixed cx_ so it cannot collide with a yaci-store migration.
CREATE INDEX CONCURRENTLY IF NOT EXISTS cx_block_no      ON ${yaci}.block ((number::integer));
CREATE INDEX CONCURRENTLY IF NOT EXISTS cx_block_hash    ON ${yaci}.block ((decode(hash, 'hex'))) WHERE number >= 0;
CREATE INDEX CONCURRENTLY IF NOT EXISTS cx_tx_id         ON ${yaci}.transaction (((block << 36) | (tx_index::bigint << 24)));
CREATE INDEX CONCURRENTLY IF NOT EXISTS cx_tx_hash       ON ${yaci}.transaction ((decode(tx_hash, 'hex')));
CREATE INDEX CONCURRENTLY IF NOT EXISTS cx_tx_out_tx_id  ON ${yaci}.address_utxo (((block << 36) | (tx_index::bigint << 24)));
CREATE INDEX CONCURRENTLY IF NOT EXISTS cx_tx_out_id     ON ${yaci}.address_utxo (((block << 36) | (tx_index::bigint << 24) | (output_index::bigint << 12)));
CREATE INDEX CONCURRENTLY IF NOT EXISTS cx_tx_metadata_tx_id ON ${yaci}.transaction_metadata (((block << 36) | (tx_index::bigint << 24)));
