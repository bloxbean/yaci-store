-- pool_retirement carries block_hash but not the block number; recover it from the block export.
--
-- ledger_tx_index is NULL in an export from before that column, which has no sub-transactions, so
-- tx_index gives the same order.
--
-- Parameters: ${files}, ${dep.block}, ${cutSlot}
WITH src AS (
    SELECT * FROM ${files} WHERE slot <= ${cutSlot}
),
blocks AS (
    SELECT hash, number FROM ${dep.block}
)
SELECT
    s.tx_hash                           AS tx_hash,
    s.cert_index                        AS cert_index,
    s.tx_index                          AS tx_index,
    COALESCE(s.ledger_tx_index, s.tx_index) AS ledger_tx_index,
    s.pool_id                           AS pool_id,
    s.retirement_epoch                  AS retirement_epoch,
    s.epoch                             AS epoch,
    s.slot                              AS slot,
    s.block_hash                        AS block_hash,
    b.number                            AS block,
    CAST(epoch(s.block_time) AS BIGINT) AS block_time
FROM src s
LEFT JOIN blocks b ON b.hash = s.block_hash
