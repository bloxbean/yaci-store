-- yaci rows for blocks 1-20 (slot = 10 * number), read by RangeProcessorPostgresIT. Run on a connection whose
-- current schema is yaci's schema, after yaci-tables.sql.
--   watched address: addr_test1watched
--   watched policy:  aa..aa (56 hex)   other policies: bb..bb, 01..01
-- Blocks 10-20 hold no transactions.

insert into block (hash, number, slot, epoch, epoch_slot, block_time, no_of_txs, era)
select lpad(to_hex(n), 64, '0'), n, n * 10, 0, n * 10, 1000 + n, 0, 6
from generate_series(1, 20) n;

-- U0 block 1/0, T1 block 2/0, T1b block 2/1, T1c block 2/2, Tz block 3/0, T2 block 3/1, T3 block 5/0, T9 block 9/0
insert into transaction (tx_hash, block, tx_index, slot, block_hash, invalid) values
    (repeat('01', 32), 1, 0, 10, lpad(to_hex(1), 64, '0'), false),
    (repeat('11', 32), 2, 0, 20, lpad(to_hex(2), 64, '0'), false),
    (repeat('12', 32), 2, 1, 20, lpad(to_hex(2), 64, '0'), false),
    (repeat('13', 32), 2, 2, 20, lpad(to_hex(2), 64, '0'), false),
    (repeat('20', 32), 3, 0, 30, lpad(to_hex(3), 64, '0'), false),
    (repeat('21', 32), 3, 1, 30, lpad(to_hex(3), 64, '0'), false),
    (repeat('31', 32), 5, 0, 50, lpad(to_hex(5), 64, '0'), false),
    (repeat('91', 32), 9, 0, 90, lpad(to_hex(9), 64, '0'), false);

insert into address_utxo (tx_hash, output_index, block, tx_index, slot, owner_addr, lovelace_amount, amounts,
                          data_hash, inline_datum, is_collateral_return) values
    -- U0#0: unwatched, spent by T3
    (repeat('01', 32), 0, 1, 0, 10, 'addr_test1other2', 5000000,
     '[{"unit":"lovelace","quantity":5000000}]', null, null, false),
    -- T1#0: holds bb..02 then aa..01, so aa..01 is at position 2
    (repeat('11', 32), 0, 2, 0, 20, 'addr_test1other', 2000000,
     ('[{"unit":"lovelace","quantity":2000000},{"unit":"' || repeat('bb', 28) || '02","quantity":5},{"unit":"'
         || repeat('aa', 28) || '01","quantity":7}]')::jsonb, null, null, false),
    -- T1#1: at the watched address, inline datum constr 0 []
    (repeat('11', 32), 1, 2, 0, 20, 'addr_test1watched', 3000000,
     '[{"unit":"lovelace","quantity":3000000}]', null, 'd87980', false),
    -- T1b#0: unwatched policy only
    (repeat('12', 32), 0, 2, 1, 20, 'addr_test1other', 1500000,
     ('[{"unit":"lovelace","quantity":1500000},{"unit":"' || repeat('01', 28) || '00","quantity":1}]')::jsonb,
     null, null, false),
    -- T1c#0: watched address, datum by hash d7..d7 whose CBOR first reaches yaci in block 7
    (repeat('13', 32), 0, 2, 2, 20, 'addr_test1watched', 1400000,
     '[{"unit":"lovelace","quantity":1400000}]', repeat('d7', 32), null, false),
    -- Tz#0: unwatched output with a datum, which must not be stored
    (repeat('20', 32), 0, 3, 0, 30, 'addr_test1other2', 1000000,
     '[{"unit":"lovelace","quantity":1000000}]', null, '182b', false),
    -- T2#0: holds aa..03, datum by hash d2..d2
    (repeat('21', 32), 0, 3, 1, 30, 'addr_test1other', 1200000,
     ('[{"unit":"lovelace","quantity":1200000},{"unit":"' || repeat('aa', 28) || '03","quantity":9}]')::jsonb,
     repeat('d2', 32), null, false),
    -- T2#1: watched address, same datum hash (one datum row)
    (repeat('21', 32), 1, 3, 1, 30, 'addr_test1watched', 1300000,
     '[{"unit":"lovelace","quantity":1300000}]', repeat('d2', 32), null, false),
    -- T3#0: unwatched
    (repeat('31', 32), 0, 5, 0, 50, 'addr_test1other', 9000000,
     '[{"unit":"lovelace","quantity":9000000}]', null, null, false),
    -- T3#1: a collateral return holding aa..01: skipped
    (repeat('31', 32), 1, 5, 0, 50, 'addr_test1other', 1000000,
     ('[{"unit":"lovelace","quantity":1000000},{"unit":"' || repeat('aa', 28) || '01","quantity":1}]')::jsonb,
     null, null, true),
    -- T9#0: holds aa..01 again (re-minted in block 9)
    (repeat('91', 32), 0, 9, 0, 90, 'addr_test1other', 1100000,
     ('[{"unit":"lovelace","quantity":1100000},{"unit":"' || repeat('aa', 28) || '01","quantity":1}]')::jsonb,
     null, null, false);

-- T3 spends T1#0 (watched asset), T1#1 (watched address) and U0#0 (unwatched)
insert into tx_input (tx_hash, output_index, spent_at_slot, spent_at_block, spent_at_block_hash, spent_tx_hash) values
    (repeat('11', 32), 0, 50, 5, lpad(to_hex(5), 64, '0'), repeat('31', 32)),
    (repeat('11', 32), 1, 50, 5, lpad(to_hex(5), 64, '0'), repeat('31', 32)),
    (repeat('01', 32), 0, 50, 5, lpad(to_hex(5), 64, '0'), repeat('31', 32));

-- Mints. Within block 2, tx 0 comes before tx 1 although its units sort after tx 1's.
insert into assets (id, slot, tx_hash, policy, asset_name, unit, fingerprint, quantity, mint_type, block, tx_index) values
    (gen_random_uuid(), 20, repeat('11', 32), repeat('aa', 28), '01', repeat('aa', 28) || '01', 'asset1p01', 7, 'MINT', 2, 0),
    (gen_random_uuid(), 20, repeat('11', 32), repeat('bb', 28), '02', repeat('bb', 28) || '02', 'asset1q02', 5, 'MINT', 2, 0),
    (gen_random_uuid(), 20, repeat('12', 32), repeat('01', 28), '00', repeat('01', 28) || '00', 'asset1r00', 1, 'MINT', 2, 1),
    (gen_random_uuid(), 30, repeat('21', 32), repeat('aa', 28), '03', repeat('aa', 28) || '03', 'asset1p03', 9, 'MINT', 3, 1),
    (gen_random_uuid(), 90, repeat('91', 32), repeat('aa', 28), '01', repeat('aa', 28) || '01', 'asset1p01', 1, 'MINT', 9, 0);

-- Datums by hash: the int 42 (seen in block 3), the int 99 (first seen in block 7, in a tx not otherwise seeded)
insert into datum (hash, datum, created_at_tx, slot) values
    (repeat('d2', 32), '182a', repeat('21', 32), 30),
    (repeat('d7', 32), '1863', repeat('71', 32), 70);
