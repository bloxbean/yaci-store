-- The chain of ConsumerQueryPlansPostgresIT, shaped like preview's: 300,000 blocks of 4,320 per epoch (tip in epoch
-- 69), one or two transactions per block (450,000), two outputs per transaction, output 0 spent in the next block.
-- Watched rows sit in the last 20% only. Run on a connection whose current schema is yaci's; the side tables are
-- in cexplorer.
insert into block (hash, number, slot, epoch, epoch_slot, block_time, no_of_txs, era)
select lpad(to_hex(n), 64, '0'), n, n * 20, n / 4320, (n * 20) % 86400, 1000 + n * 20, 1 + n % 2, 6
from generate_series(1, 300000) n;
-- an epoch boundary block, as yaci stores them: the number of epoch 0's last block, one slot later, no transactions
insert into block (hash, number, slot, epoch, epoch_slot, block_time, no_of_txs, era)
values (rpad('ebb', 64, 'e'), 4319, 86381, 1, 0, 87381, 0, 1);
insert into transaction (tx_hash, block, tx_index, slot, block_hash, invalid)
select md5('t' || b || '/' || i) || md5('u' || b || '/' || i), b, i, b * 20, lpad(to_hex(b), 64, '0'), false
from generate_series(1, 300000) b, generate_series(0, 1) i where i <= b % 2;
insert into transaction (tx_hash, block, tx_index, slot)
select md5('g' || g) || md5('h' || g), -1, null, 0 from generate_series(1, 50) g;
insert into address_utxo (tx_hash, output_index, block, tx_index, slot, owner_addr, lovelace_amount, amounts, data_hash,
                          inline_datum)
select t.tx_hash, o, t.block, t.tx_index, t.slot, 'addr' || ((t.block + o) % 5000), 1000000,
       '[{"unit":"lovelace","quantity":1000000}]', case when o = 1 then md5(t.tx_hash) || md5(t.tx_hash) end,
       case when o = 0 and t.block % 11 = 0 then 'd87980' end
from transaction t, generate_series(0, 1) o where t.block > 0;
insert into tx_input (tx_hash, output_index, spent_at_slot, spent_at_block, spent_at_block_hash, spent_tx_hash)
select t.tx_hash, 0, t2.slot, t2.block, t2.block_hash, t2.tx_hash
from transaction t join transaction t2 on t2.block = t.block + 1 and t2.tx_index = 0;
insert into transaction_metadata (id, slot, tx_hash, label, body, block, tx_index)
select gen_random_uuid(), slot, tx_hash, '674', '{"a":1}', block, tx_index from transaction where block > 0 and block % 7 = 0;
insert into datum (hash, datum, created_at_tx, slot)
select md5(tx_hash) || md5(tx_hash), 'd87980', tx_hash, slot from transaction where block > 0 and block % 3 = 0;
insert into epoch_param (epoch, params) select e, '{"protocol_major_ver":7,"max_tx_size":16384}' from generate_series(0, 70) e;

-- Watched tokens, each at output 1 of tx 0 at one script address (addrtok): ident 1 every 60th block from 240,000
-- (1,001 UTxOs), ident 2 every 120th (500), idents 3-5 three or four UTxOs from block 280,000 (epoch 64), ident 6
-- three UTxOs at 241,000-242,000 (its latest far below the tip).
insert into cexplorer.multi_asset (id, policy, name, fingerprint, first_block, first_slot)
select i, decode(repeat(lpad(to_hex(i), 2, '0'), 28), 'hex'), '', 'asset' || i, 240000, 4800000 from generate_series(1, 6) i;
create temp table token_block (ident bigint, block bigint);
insert into token_block select 1, b from generate_series(240000, 300000, 60) b;
insert into token_block select 2, b from generate_series(240030, 300000, 120) b;
insert into token_block values (3, 280000), (3, 285000), (3, 290000), (4, 280500), (4, 286000), (4, 291000), (4, 299000),
  (5, 281000), (5, 287000), (5, 292000), (6, 241000), (6, 241500), (6, 242000);
insert into cexplorer.watched_asset_output (tx_hash, output_index, position, ident, quantity, tx_out_id, id, block, slot)
select t.tx_hash, 1, k.ident, k.ident, 1, (t.block << 36) | (1::bigint << 12), (t.block << 36) | (1::bigint << 12) | k.ident,
       t.block, t.slot
from token_block k join transaction t on t.block = k.block and t.tx_index = 0;
update address_utxo au set owner_addr = 'addrtok' from cexplorer.watched_asset_output w
where w.tx_hash = au.tx_hash and w.output_index = au.output_index;
-- the UTxOs of idents 1 and 3 are spent by tx 1 of the next block (back to the script address: bridge and spend rows)
insert into tx_input (tx_hash, output_index, spent_at_slot, spent_at_block, spent_at_block_hash, spent_tx_hash)
select distinct w.tx_hash, 1, t2.slot, t2.block, t2.block_hash, t2.tx_hash
from cexplorer.watched_asset_output w join transaction t2 on t2.block = w.block + 1 and t2.tx_index = 1
where w.ident in (1, 3);
-- watched outputs: the token outputs and the outputs at the watched address addr7 (from block 240,000)
insert into cexplorer.watched_output (tx_out_id, tx_id, tx_hash, output_index, block, slot, data_hash)
select distinct (t.block << 36) | (t.tx_index::bigint << 24) | (au.output_index::bigint << 12),
       (t.block << 36) | (t.tx_index::bigint << 24), au.tx_hash, au.output_index, t.block, t.slot, au.data_hash
from address_utxo au join transaction t on t.tx_hash = au.tx_hash
where (au.owner_addr = 'addr7' and t.block >= 240000)
   or exists (select 1 from cexplorer.watched_asset_output w where w.tx_hash = au.tx_hash and w.output_index = au.output_index);
insert into cexplorer.watched_tx_in (tx_in_id, tx_out_id, tx_out_index, block, slot)
select (t2.block << 36) | (t2.tx_index::bigint << 24), o.tx_id, o.output_index, t2.block, t2.slot
from cexplorer.watched_output o
join tx_input ti on ti.tx_hash = o.tx_hash and ti.output_index = o.output_index
join transaction t2 on t2.tx_hash = ti.spent_tx_hash;
insert into cexplorer.datum (hash, value, bytes, cbor_md5)
select distinct decode(o.data_hash, 'hex'), '{"constructor":0,"fields":[]}'::jsonb, decode('d87980', 'hex'), null::text
from cexplorer.watched_output o where o.data_hash is not null;
insert into cexplorer.datum (hash, value, bytes, cbor_md5)
values (decode(repeat('dd', 32), 'hex'), '{"constructor":0,"fields":[]}'::jsonb, decode('d87980', 'hex'), md5('d87980'));
insert into cexplorer.epoch_nonce (epoch, nonce) select e, decode('00', 'hex') from generate_series(0, 70) e;
