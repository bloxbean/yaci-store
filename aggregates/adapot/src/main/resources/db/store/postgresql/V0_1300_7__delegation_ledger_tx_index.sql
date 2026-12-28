-- Delegations are ordered by ledger_tx_index, so the index of V0_1300_3 follows it.
DROP INDEX IF EXISTS idx_delegation_addr_epoch_slot_txid_certid;

CREATE INDEX idx_delegation_addr_epoch_slot_ledger_txid_certid
    ON delegation(address, epoch, slot, ledger_tx_index, cert_index);
