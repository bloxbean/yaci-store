-- Position of the transaction in the order the ledger applies a block: the sub-transactions of a
-- transaction come before it. tx_index stays the position of the top-level transaction.
-- Rows stored so far have no sub-transactions, so both positions are the same.

ALTER TABLE stake_registration ADD COLUMN ledger_tx_index INT;
UPDATE stake_registration SET ledger_tx_index = tx_index;

ALTER TABLE delegation ADD COLUMN ledger_tx_index INT;
UPDATE delegation SET ledger_tx_index = tx_index;
ALTER TABLE delegation MODIFY ledger_tx_index INT NOT NULL;

ALTER TABLE pool_registration ADD COLUMN ledger_tx_index INT;
UPDATE pool_registration SET ledger_tx_index = tx_index;
ALTER TABLE pool_registration MODIFY ledger_tx_index INT NOT NULL;

ALTER TABLE pool_retirement ADD COLUMN ledger_tx_index INT;
UPDATE pool_retirement SET ledger_tx_index = tx_index;
ALTER TABLE pool_retirement MODIFY ledger_tx_index INT NOT NULL;

ALTER TABLE pool ADD COLUMN ledger_tx_index INT;
UPDATE pool SET ledger_tx_index = tx_index;
ALTER TABLE pool MODIFY ledger_tx_index INT NOT NULL;
