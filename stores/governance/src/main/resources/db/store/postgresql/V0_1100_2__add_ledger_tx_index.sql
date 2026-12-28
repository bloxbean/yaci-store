-- Position of the transaction in the order the ledger applies a block: the sub-transactions of a
-- transaction come before it. tx_index stays the position of the top-level transaction.
-- Rows stored so far have no sub-transactions, so both positions are the same.

ALTER TABLE gov_action_proposal ADD COLUMN ledger_tx_index INT;
UPDATE gov_action_proposal SET ledger_tx_index = tx_index;
ALTER TABLE gov_action_proposal ALTER COLUMN ledger_tx_index SET NOT NULL;

ALTER TABLE voting_procedure ADD COLUMN ledger_tx_index INT;
UPDATE voting_procedure SET ledger_tx_index = tx_index;
ALTER TABLE voting_procedure ALTER COLUMN ledger_tx_index SET NOT NULL;

ALTER TABLE committee_registration ADD COLUMN ledger_tx_index INT;
UPDATE committee_registration SET ledger_tx_index = tx_index;
ALTER TABLE committee_registration ALTER COLUMN ledger_tx_index SET NOT NULL;

ALTER TABLE committee_deregistration ADD COLUMN ledger_tx_index INT;
UPDATE committee_deregistration SET ledger_tx_index = tx_index;
ALTER TABLE committee_deregistration ALTER COLUMN ledger_tx_index SET NOT NULL;

ALTER TABLE delegation_vote ADD COLUMN ledger_tx_index INT;
UPDATE delegation_vote SET ledger_tx_index = tx_index;
ALTER TABLE delegation_vote ALTER COLUMN ledger_tx_index SET NOT NULL;

ALTER TABLE drep_registration ADD COLUMN ledger_tx_index INT;
UPDATE drep_registration SET ledger_tx_index = tx_index;
ALTER TABLE drep_registration ALTER COLUMN ledger_tx_index SET NOT NULL;

ALTER TABLE drep ADD COLUMN ledger_tx_index INT;
UPDATE drep SET ledger_tx_index = tx_index;
ALTER TABLE drep ALTER COLUMN ledger_tx_index SET NOT NULL;
