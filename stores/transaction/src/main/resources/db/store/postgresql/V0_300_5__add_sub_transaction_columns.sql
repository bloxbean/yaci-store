ALTER TABLE transaction ADD COLUMN parent_tx_hash VARCHAR(64);
ALTER TABLE transaction ADD COLUMN sub_tx_index INT;

CREATE INDEX idx_transaction_parent_tx_hash ON transaction (parent_tx_hash) WHERE parent_tx_hash IS NOT NULL;
