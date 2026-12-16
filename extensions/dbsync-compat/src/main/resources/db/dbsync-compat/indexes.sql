-- One CREATE INDEX CONCURRENTLY statement per line; ${yaci} is replaced with yaci-store's schema.
-- Run outside any transaction. Every index is prefixed cx_ so it cannot collide with a yaci-store migration.
-- Ids take tx_index from transaction only (cx_tx_id); datum is reached by its creating transaction
-- (cx_datum_created_at_tx, for CBOR first seen in a range). tx_out reads address_utxo by its primary key only.
CREATE INDEX CONCURRENTLY IF NOT EXISTS cx_block_no            ON ${yaci}.block ((number::integer));
CREATE INDEX CONCURRENTLY IF NOT EXISTS cx_block_hash          ON ${yaci}.block ((decode(hash, 'hex'))) WHERE number >= 0;
CREATE INDEX CONCURRENTLY IF NOT EXISTS cx_tx_id               ON ${yaci}.transaction (((block << 36) | (tx_index::bigint << 24)));
CREATE INDEX CONCURRENTLY IF NOT EXISTS cx_tx_hash             ON ${yaci}.transaction ((decode(tx_hash, 'hex')));
CREATE INDEX CONCURRENTLY IF NOT EXISTS cx_datum_created_at_tx ON ${yaci}.datum (created_at_tx);
