-- dbsync-compat: db-sync shaped views over yaci-store plus the side tables the worker fills.
-- ${schema} is the compat schema, ${yaci} is yaci-store's own schema. Column names and types of the
-- views match db-sync 13.7 exactly: sqlx decodes strictly.

-- multi_asset: one row per asset unit first seen, id assigned once in first-mint order.
CREATE SEQUENCE IF NOT EXISTS ${schema}.multi_asset_id_seq;
CREATE TABLE IF NOT EXISTS ${schema}.multi_asset (
  id          bigint PRIMARY KEY DEFAULT nextval('${schema}.multi_asset_id_seq'),
  policy      bytea NOT NULL,
  name        bytea NOT NULL,
  fingerprint varchar,
  first_block bigint,
  first_slot  bigint
);
CREATE INDEX IF NOT EXISTS cx_multi_asset_policy_name     ON ${schema}.multi_asset (policy, name);
CREATE INDEX IF NOT EXISTS cx_multi_asset_policy_name_hex ON ${schema}.multi_asset ((encode(policy, 'hex')), (encode(name, 'hex')));
-- rollbacks delete multi_asset rows first minted past the fork point
CREATE INDEX IF NOT EXISTS cx_multi_asset_first_block     ON ${schema}.multi_asset (first_block);

-- datum: db-sync detailed-schema JSON for the datums of watched outputs.
CREATE TABLE IF NOT EXISTS ${schema}.datum (
  hash     bytea PRIMARY KEY,
  value    jsonb,
  bytes    bytea,
  cbor_md5 text
);
CREATE INDEX IF NOT EXISTS cx_datum_cbor_md5 ON ${schema}.datum (cbor_md5);

-- epoch_nonce: epoch nonce and the intermediate nonces it is derived from.
CREATE TABLE IF NOT EXISTS ${schema}.epoch_nonce (
  epoch           integer PRIMARY KEY,
  nonce           bytea,
  evolving_nonce  bytea,
  candidate_nonce bytea,
  lab_nonce       bytea,
  slot            bigint,
  block           bigint
);

-- watched_tx_in: spends of watched outputs only (a view over all of tx_input made the planner walk
-- every spend in a window). block and slot are the spending block, kept for rollback.
-- yaci's block hash of each of the newest 2160 processed blocks (Cardano's k), written with the checkpoint; a
-- rollback's fork point is the highest of them yaci still has.
CREATE TABLE IF NOT EXISTS ${schema}.recent_block (
  block bigint      PRIMARY KEY,
  hash  varchar(64) NOT NULL
);

CREATE TABLE IF NOT EXISTS ${schema}.watched_tx_in (
  tx_in_id     bigint   NOT NULL,
  tx_out_id    bigint   NOT NULL,
  tx_out_index smallint NOT NULL,
  block        bigint,
  slot         bigint,
  PRIMARY KEY (tx_out_id, tx_out_index)
);
CREATE INDEX IF NOT EXISTS cx_watched_tx_in_tx_in_id ON ${schema}.watched_tx_in (tx_in_id);
CREATE INDEX IF NOT EXISTS cx_watched_tx_in_block    ON ${schema}.watched_tx_in (block);

-- watched_asset_output: one row per (output, asset) for watched assets only, with the synthesized ids
-- stored so ma_tx_out needs no join to address_utxo. Collateral-return outputs are left out.
CREATE TABLE IF NOT EXISTS ${schema}.watched_asset_output (
  tx_hash      varchar  NOT NULL,
  output_index smallint NOT NULL,
  position     integer  NOT NULL,
  ident        bigint   NOT NULL,
  quantity     numeric  NOT NULL,
  tx_out_id    bigint   NOT NULL,
  id           bigint   NOT NULL,
  block        bigint,
  slot         bigint,
  PRIMARY KEY (tx_hash, output_index, position)
);
CREATE INDEX IF NOT EXISTS cx_watched_asset_output_ident_id  ON ${schema}.watched_asset_output (ident, id);
CREATE INDEX IF NOT EXISTS cx_watched_asset_output_tx_out_id ON ${schema}.watched_asset_output (tx_out_id);
CREATE INDEX IF NOT EXISTS cx_watched_asset_output_block     ON ${schema}.watched_asset_output (block);

CREATE OR REPLACE VIEW ${schema}.block AS
SELECT b.number                                         AS id,
       decode(b.hash, 'hex')                            AS hash,
       b.epoch                                          AS epoch_no,
       b.slot                                           AS slot_no,
       b.epoch_slot                                     AS epoch_slot_no,
       b.number::integer                                AS block_no,
       (to_timestamp(b.block_time) AT TIME ZONE 'UTC')  AS time,
       b.no_of_txs::bigint                              AS tx_count
FROM ${yaci}.block b
WHERE b.number >= 0;

CREATE OR REPLACE VIEW ${schema}.tx AS
SELECT (t.block << 36) | (t.tx_index::bigint << 24) AS id,
       decode(t.tx_hash, 'hex')                    AS hash,
       t.block                                     AS block_id,
       t.tx_index                                  AS block_index,
       NOT coalesce(t.invalid, false)              AS valid_contract
FROM ${yaci}.transaction t;

CREATE OR REPLACE VIEW ${schema}.tx_out AS
SELECT (au.block << 36) | (au.tx_index::bigint << 24) | (au.output_index::bigint << 12) AS id,
       (au.block << 36) | (au.tx_index::bigint << 24)                                   AS tx_id,
       au.output_index                                                                  AS index,
       au.owner_addr                                                                    AS address,
       au.lovelace_amount::numeric                                                      AS value,
       coalesce(decode(au.data_hash, 'hex'),
                (SELECT d.hash FROM ${schema}.datum d WHERE d.cbor_md5 = md5(au.inline_datum) LIMIT 1)) AS data_hash,
       (SELECT (st.block << 36) | (st.tx_index::bigint << 24)
          FROM ${yaci}.tx_input ti
          JOIN ${yaci}.transaction st ON st.tx_hash = ti.spent_tx_hash
         WHERE ti.tx_hash = au.tx_hash AND ti.output_index = au.output_index)            AS consumed_by_tx_id
FROM ${yaci}.address_utxo au
WHERE NOT coalesce(au.is_collateral_return, false);

CREATE OR REPLACE VIEW ${schema}.tx_in AS
SELECT w.tx_in_id     AS id,
       w.tx_in_id     AS tx_in_id,
       w.tx_out_id    AS tx_out_id,
       w.tx_out_index AS tx_out_index,
       NULL::bigint   AS redeemer_id
FROM ${schema}.watched_tx_in w;

CREATE OR REPLACE VIEW ${schema}.ma_tx_out AS
SELECT w.id, w.quantity, w.tx_out_id, w.ident
FROM ${schema}.watched_asset_output w;

CREATE OR REPLACE VIEW ${schema}.tx_metadata AS
SELECT (tm.block << 36) | (tm.tx_index::bigint << 24) AS tx_id,
       tm.label::numeric                              AS key,
       tm.body::jsonb                                 AS json
FROM ${yaci}.transaction_metadata tm;

CREATE OR REPLACE VIEW ${schema}.epoch_param AS
SELECT ep.epoch                                   AS epoch_no,
       (ep.params ->> 'max_tx_size')::integer     AS max_tx_size,
       n.nonce                                    AS nonce
FROM ${yaci}.epoch_param ep
LEFT JOIN ${schema}.epoch_nonce n ON n.epoch = ep.epoch;
