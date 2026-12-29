-- pool_registration carries block_hash but not the block number, which the operational table stores.
-- Recover it by joining the block export, and rename vrf_key_hash to the operational vrf_key.
--
-- v2 carries margin_numerator and margin_denominator. The AdaPot reward calculation reads the exact
-- rational rather than the float, so a snapshot without them makes every pool split rewards at
-- margin zero. Requires an export produced after the exporter was widened.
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
    s.vrf_key_hash                      AS vrf_key,
    s.pledge                            AS pledge,
    s.cost                              AS cost,
    s.margin                            AS margin,
    s.margin_numerator                  AS margin_numerator,
    s.margin_denominator                AS margin_denominator,
    s.reward_account                    AS reward_account,
    s.pool_owners                       AS pool_owners,
    s.relays                            AS relays,
    s.metadata_url                      AS metadata_url,
    s.metadata_hash                     AS metadata_hash,
    s.epoch                             AS epoch,
    s.slot                              AS slot,
    s.block_hash                        AS block_hash,
    b.number                            AS block,
    CAST(epoch(s.block_time) AS BIGINT) AS block_time
FROM src s
LEFT JOIN blocks b ON b.hash = s.block_hash
