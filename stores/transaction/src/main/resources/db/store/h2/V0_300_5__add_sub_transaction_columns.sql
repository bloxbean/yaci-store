ALTER TABLE transaction ADD COLUMN parent_tx_hash VARCHAR(64);
ALTER TABLE transaction ADD COLUMN sub_tx_index INT;
