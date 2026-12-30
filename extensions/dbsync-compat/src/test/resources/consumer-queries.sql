-- The db-sync queries of the consumer the views are built for, verbatim, plus the id lookups a parity check runs
-- against both databases (mean_*). One query per "@query <name>" header; $n are the consumer's bind parameters.

-- @query latest_block
SELECT block.block_no, block.hash, block.epoch_no, block.slot_no, block.time
FROM block WHERE block.block_no IS NOT NULL ORDER BY block.block_no DESC LIMIT 1

-- @query blocks_by_numbers
SELECT block_no, hash, epoch_no, slot_no, time FROM block
WHERE block_no >= $1 AND block_no <= $2 ORDER BY block_no ASC

-- @query highest_block
SELECT block_no, hash, epoch_no, slot_no, time FROM block
WHERE block_no <= $1 AND $2 <= slot_no AND slot_no <= $3 AND $4 <= time AND time <= $5
ORDER BY block_no DESC LIMIT 1

-- @query block_by_hash
SELECT block_no, hash, epoch_no, slot_no, time FROM block WHERE hash = $1

-- @query cn_block_by_hash
SELECT block_no AS block_number, hash AS hash, epoch_no AS epoch_number,
slot_no AS slot_number, time, tx_count FROM block WHERE hash = $1

-- @query block_info_for_tx_hash
SELECT block.block_no AS block_number, tx.block_index AS tx_ix
FROM tx JOIN block ON block.id = tx.block_id WHERE tx.hash = $1

-- @query latest_stable_epoch
SELECT stable_block.epoch_no - 1 as epoch_no
FROM block INNER JOIN block as stable_block ON block.block_no - $1 = stable_block.block_no
WHERE block.block_no IS NOT NULL ORDER BY block.block_no DESC LIMIT 1

-- @query epoch_nonce
SELECT nonce FROM epoch_param WHERE epoch_no = $1

-- @query epoch_for_block_hash
SELECT epoch_no FROM block WHERE hash = $1

-- @query max_tx_size
SELECT MAX(epoch_param.max_tx_size)::BIGINT FROM block JOIN epoch_param ON epoch_param.epoch_no = block.epoch_no WHERE block.block_no = $1

-- @query resolve_ident
SELECT id FROM multi_asset WHERE policy = $1 AND name = $2

-- @query token_utxo_for_epoch
SELECT origin_tx.hash AS origin_tx_hash, tx_out.index AS utxo_index,
origin_block.epoch_no AS tx_epoch_no, origin_block.block_no AS tx_block_no, origin_block.slot_no AS tx_slot_no,
origin_tx.block_index AS tx_block_index, datum.value AS datum
FROM ma_tx_out
INNER JOIN tx_out ON ma_tx_out.tx_out_id = tx_out.id
INNER JOIN tx origin_tx ON tx_out.tx_id = origin_tx.id
INNER JOIN block origin_block ON origin_tx.block_id = origin_block.id
LEFT JOIN datum ON tx_out.data_hash = datum.hash
WHERE ma_tx_out.ident = $1 AND origin_block.epoch_no <= $2
ORDER BY tx_block_no DESC, origin_tx.block_index DESC LIMIT 1

-- @query governance_body_utxo
SELECT datum.value::jsonb AS full_datum, block.block_no as block_number,
block.hash as block_hash, tx.block_index as tx_index_in_block, tx.hash AS tx_hash, tx_out.index AS utxo_index
FROM tx_out JOIN datum ON tx_out.data_hash = datum.hash JOIN tx ON tx.id = tx_out.tx_id
JOIN block ON block.id = tx.block_id JOIN ma_tx_out ON ma_tx_out.tx_out_id = tx_out.id
JOIN multi_asset ma ON ma.id = ma_tx_out.ident
WHERE tx_out.address = $1 AND ma.policy = $2 AND block.block_no <= $3
ORDER BY block.block_no DESC, tx.block_index DESC LIMIT 1

-- @query low_bounds
SELECT low_tx.tx_id, low_tx_out.tx_out_id, low_ma_tx_out.ma_tx_out_id, low_tx_in.tx_in_id
FROM (SELECT COALESCE ((SELECT id FROM block WHERE block_no = $1 LIMIT 1), 0) AS id) AS block,
LATERAL (SELECT COALESCE((SELECT id FROM tx WHERE block_id < block.id ORDER BY block_id DESC LIMIT 1), 0) AS tx_id) AS low_tx,
LATERAL (SELECT COALESCE((SELECT id FROM tx_out WHERE tx_id <= low_tx.tx_id ORDER BY tx_id DESC LIMIT 1), 0) AS tx_out_id) AS low_tx_out,
LATERAL (SELECT COALESCE((SELECT id FROM ma_tx_out WHERE tx_out_id <= low_tx_out.tx_out_id ORDER BY tx_out_id DESC LIMIT 1), 0) AS ma_tx_out_id) AS low_ma_tx_out,
LATERAL (SELECT COALESCE((SELECT id FROM tx_in WHERE tx_in.tx_in_id <= low_tx.tx_id ORDER BY tx_in_id DESC LIMIT 1), 0) AS tx_in_id) AS low_tx_in

-- @query high_bounds
SELECT high_tx.tx_id, high_tx_out.tx_out_id, high_ma_tx_out.ma_tx_out_id, high_tx_in.tx_in_id
FROM (SELECT id FROM block WHERE block_no = $1 LIMIT 1) AS block,
LATERAL (SELECT COALESCE((SELECT id FROM tx WHERE block_id > block.id ORDER BY block_id ASC LIMIT 1), 9223372036854775807) AS tx_id) AS high_tx,
LATERAL (SELECT COALESCE((SELECT id FROM tx_out WHERE tx_id >= high_tx.tx_id ORDER BY tx_id ASC LIMIT 1), 9223372036854775807) AS tx_out_id) AS high_tx_out,
LATERAL (SELECT COALESCE((SELECT id FROM ma_tx_out WHERE tx_out_id >= high_tx_out.tx_out_id ORDER BY tx_out_id ASC LIMIT 1), 9223372036854775807) AS ma_tx_out_id) AS high_ma_tx_out,
LATERAL (SELECT COALESCE((SELECT id FROM tx_in WHERE tx_in.tx_in_id >= high_tx.tx_id ORDER BY tx_in_id ASC LIMIT 1), 9223372036854775807) AS tx_in_id) AS high_tx_in

-- @query registrations
SELECT datum.value::jsonb AS full_datum, block.block_no AS block_number, block.hash AS block_hash,
block.time AS block_timestamp, tx.block_index AS tx_index_in_block, tx.hash AS tx_hash, tx_out.index AS utxo_index
FROM block JOIN tx ON tx.block_id = block.id JOIN tx_out ON tx_out.tx_id = tx.id
JOIN datum ON tx_out.data_hash = datum.hash JOIN ma_tx_out ON ma_tx_out.tx_out_id = tx_out.id
WHERE tx.id >= $9 AND tx.id <= $10 AND tx_out.id >= $11 AND tx_out.id <= $12
AND ma_tx_out.id >= $13 AND ma_tx_out.id <= $14 AND block.block_no >= $3 AND block.block_no <= $5
AND tx_out.address = $1 AND ma_tx_out.ident = $2 AND ma_tx_out.quantity = 1
AND (block.block_no > $3 OR (block.block_no = $3 AND tx.block_index >= $4))
AND (block.block_no < $5 OR (block.block_no = $5 AND tx.block_index < $6))
ORDER BY block.block_no, tx.block_index, tx_out.index LIMIT $7 OFFSET $8

-- @query deregistrations
SELECT datum.value::jsonb AS full_datum, block.block_no as block_number, block.hash as block_hash,
block.time as block_timestamp, tx.block_index as tx_index_in_block, tx.hash AS tx_hash, tx_tx_out.hash as utxo_tx_hash,
tx_out.index as utxo_index
FROM block JOIN tx ON tx.block_id = block.id JOIN tx_in ON tx_in.tx_in_id = tx.id
JOIN tx_out ON tx_out.tx_id = tx_in.tx_out_id AND tx_out.index = tx_in.tx_out_index
JOIN tx as tx_tx_out ON tx_out.tx_id = tx_tx_out.id JOIN datum ON datum.hash = tx_out.data_hash
WHERE block.block_no >= $2 AND block.block_no <= $4 AND tx_out.address = $1
AND (block.block_no > $2 OR (block.block_no = $2 AND tx.block_index >= $3))
AND (block.block_no < $4 OR (block.block_no = $4 AND tx.block_index < $5))
AND tx.id >= $8 AND tx.id <=$9 AND tx_in.id >= $10 AND tx_in.id <= $11
ORDER BY block.block_no, tx.block_index, tx_tx_out.hash, tx_out.index LIMIT $6 OFFSET $7

-- @query asset_creates
SELECT block.block_no AS block_number, block.hash AS block_hash, block.time AS block_timestamp,
tx.block_index AS tx_index_in_block, ma_tx_out.quantity::BIGINT AS quantity, tx_out.address AS holder_address,
tx.hash AS tx_hash, tx_out.index AS utxo_index
FROM block JOIN tx ON tx.block_id = block.id JOIN tx_out ON tx_out.tx_id = tx.id
JOIN ma_tx_out ON ma_tx_out.tx_out_id = tx_out.id
WHERE tx.id >= $8 AND tx.id <= $9 AND tx_out.id >= $10 AND tx_out.id <= $11
AND ma_tx_out.id >= $12 AND ma_tx_out.id <= $13 AND block.block_no >= $2 AND block.block_no <= $4
AND ma_tx_out.ident = $1
AND (block.block_no > $2 OR (block.block_no = $2 AND tx.block_index >= $3))
AND (block.block_no < $4 OR (block.block_no = $4 AND tx.block_index < $5))
ORDER BY block.block_no, tx.block_index, tx_out.index LIMIT $6 OFFSET $7

-- @query asset_spends
SELECT spending_block.block_no AS block_number, spending_block.hash AS block_hash,
spending_block.time AS block_timestamp, spending_tx.block_index AS tx_index_in_block,
ma_tx_out.quantity::BIGINT AS quantity, tx_out.address AS holder_address, tx.hash AS utxo_tx_hash,
tx_out.index AS utxo_index, spending_tx.hash AS spending_tx_hash
FROM block AS spending_block JOIN tx AS spending_tx ON spending_tx.block_id = spending_block.id
JOIN tx_in ON tx_in.tx_in_id = spending_tx.id
JOIN tx_out ON tx_out.tx_id = tx_in.tx_out_id AND tx_out.index = tx_in.tx_out_index
JOIN tx ON tx_out.tx_id = tx.id JOIN ma_tx_out ON ma_tx_out.tx_out_id = tx_out.id
WHERE spending_block.block_no >= $2 AND spending_block.block_no <= $4 AND ma_tx_out.ident = $1
AND (spending_block.block_no > $2 OR (spending_block.block_no = $2 AND spending_tx.block_index >= $3))
AND (spending_block.block_no < $4 OR (spending_block.block_no = $4 AND spending_tx.block_index < $5))
AND spending_tx.id >= $8 AND spending_tx.id <=$9 AND tx_in.id >= $10 AND tx_in.id <= $11
ORDER BY spending_block.block_no, spending_tx.block_index, tx.hash, tx_out.index LIMIT $6 OFFSET $7

-- @query bridge_txs
WITH
bridge_inputs AS (SELECT tx_out.consumed_by_tx_id AS consuming_tx_id, ma_tx_out.quantity AS quantity FROM tx_out
JOIN ma_tx_out ON ma_tx_out.tx_out_id = tx_out.id JOIN multi_asset ON multi_asset.id = ma_tx_out.ident
WHERE multi_asset.policy = $3 AND multi_asset.name = $4 AND tx_out.address = $1 AND tx_out.consumed_by_tx_id IS NOT NULL),
bridge_outputs AS (SELECT tx_out.tx_id AS producing_tx_id, ma_tx_out.quantity AS quantity FROM tx_out
JOIN ma_tx_out ON ma_tx_out.tx_out_id = tx_out.id JOIN multi_asset ON multi_asset.id = ma_tx_out.ident
WHERE multi_asset.policy = $3 AND multi_asset.name = $4 AND tx_out.address = $1),
reserve_inputs AS (SELECT tx_out.consumed_by_tx_id AS consuming_tx_id, ma_tx_out.quantity AS quantity FROM tx_out
JOIN ma_tx_out ON ma_tx_out.tx_out_id = tx_out.id JOIN multi_asset ON multi_asset.id = ma_tx_out.ident
WHERE multi_asset.policy = $3 AND multi_asset.name = $4 AND tx_out.address = $2 AND tx_out.consumed_by_tx_id IS NOT NULL),
reserve_outputs AS (SELECT tx_out.tx_id AS producing_tx_id, ma_tx_out.quantity AS quantity FROM tx_out
JOIN ma_tx_out ON ma_tx_out.tx_out_id = tx_out.id JOIN multi_asset ON multi_asset.id = ma_tx_out.ident
WHERE multi_asset.policy = $3 AND multi_asset.name = $4 AND tx_out.address = $2),
relevant_txs AS (SELECT DISTINCT producing_tx_id AS tx_id FROM bridge_outputs)
SELECT * FROM (SELECT block.block_no AS block_number, tx.block_index AS tx_ix, tx.hash AS tx_hash,
 tx_metadata.json AS c2m_metadata,
 COALESCE((SELECT sum(quantity) FROM bridge_inputs WHERE consuming_tx_id = tx.id), 0) AS bridge_in,
 COALESCE((SELECT sum(quantity) FROM bridge_outputs WHERE producing_tx_id = tx.id), 0) AS bridge_out,
 COALESCE((SELECT sum(quantity) FROM reserve_inputs WHERE consuming_tx_id = tx.id), 0) AS reserve_in,
 COALESCE((SELECT sum(quantity) FROM reserve_outputs WHERE producing_tx_id = tx.id), 0) AS reserve_out
FROM tx JOIN block ON block.id = tx.block_id JOIN relevant_txs ON relevant_txs.tx_id = tx.id
LEFT JOIN tx_metadata ON tx_metadata.tx_id = tx.id AND tx_metadata.key = $5
WHERE block.block_no <= $6 AND block.block_no > 0) AS bridge_tx_totals
WHERE bridge_out > bridge_in OR reserve_in > reserve_out ORDER BY block_number, tx_ix LIMIT null

-- @query mean_tx_block
SELECT b.block_no FROM tx t JOIN block b ON b.id = t.block_id WHERE t.id = $1

-- @query mean_tx_out_block
SELECT b.block_no FROM tx_out o JOIN tx t ON t.id = o.tx_id JOIN block b ON b.id = t.block_id WHERE o.id = $1

-- @query mean_tx
SELECT b.block_no, t.block_index FROM tx t JOIN block b ON b.id = t.block_id WHERE t.id = $1

-- @query mean_tx_out
SELECT t.hash, o.index FROM tx_out o JOIN tx t ON t.id = o.tx_id WHERE o.id = $1

-- @query mean_ma_tx_out
SELECT t.hash, o.index, m.policy, m.name FROM ma_tx_out x JOIN tx_out o ON o.id = x.tx_out_id JOIN tx t ON t.id = o.tx_id JOIN multi_asset m ON m.id = x.ident WHERE x.id = $1
