-- Position of the transaction in the order the ledger applies a block: the sub-transactions of a
-- transaction come before it. tx_index stays the position of the top-level transaction. The latest row of
-- a token or a registry node is chosen by slot, then ledger_tx_index.
-- Both positions are the same in a block without sub-transactions. A database that already stored Dijkstra
-- blocks must sync them again.

ALTER TABLE cip68_metadata ADD COLUMN ledger_tx_index INT;
UPDATE cip68_metadata SET ledger_tx_index = tx_index;
ALTER TABLE cip68_metadata ALTER COLUMN ledger_tx_index SET NOT NULL;

ALTER TABLE cip113_registry_node ADD COLUMN ledger_tx_index INT;
UPDATE cip113_registry_node SET ledger_tx_index = tx_index;
ALTER TABLE cip113_registry_node ALTER COLUMN ledger_tx_index SET NOT NULL;
