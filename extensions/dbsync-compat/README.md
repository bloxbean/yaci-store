# DB-Sync Compat Extension

Keeps a [cardano-db-sync](https://github.com/IntersectMBO/cardano-db-sync) 13.7 compatible schema current from the
yaci-store tables, so a client that reads db-sync can read yaci-store instead. The schema is a set of views over
yaci-store's own tables plus a few small side tables that a background worker keeps up to date, after each yaci-store
block transaction has committed.

**PostgreSQL only.** Off by default.

> Enabling the module builds large indexes on yaci-store's tables in the background, and the first catch-up of the
> side tables can take a long time on a synced mainnet database. Plan for the extra disk and I/O.

## Supported db-sync subset

Column names and types match db-sync 13.7 exactly, because some clients decode them strictly.

| Table | Columns |
|-------|---------|
| `block` | `id`, `hash`, `epoch_no`, `slot_no`, `epoch_slot_no`, `block_no`, `time`, `tx_count` |
| `tx` | `id`, `hash`, `block_id`, `block_index`, `valid_contract` |
| `tx_out` | `id`, `tx_id`, `index`, `address`, `value`, `data_hash`, `consumed_by_tx_id` |
| `tx_in` | `id`, `tx_in_id`, `tx_out_id`, `tx_out_index`, `redeemer_id` (spends of watched outputs only) |
| `ma_tx_out` | `id`, `quantity`, `tx_out_id`, `ident` (watched assets only) |
| `multi_asset` | `id`, `policy`, `name`, `fingerprint`, `unit` |
| `tx_metadata` | `tx_id`, `key`, `json` |
| `epoch_param` | `epoch_no`, `max_tx_size`, `nonce` |
| `datum` | `id`, `hash`, `value`, `bytes`, `cbor_md5` |

Ids are synthesized from chain position: `block.id` is the block number, `tx.id = block << 36 | tx_index << 24`,
`tx_out.id = tx.id | output_index << 12`, `ma_tx_out.id = tx_out.id | position` (position is 1-based among the
non-lovelace entries of the output).

## Properties

All under `store.dbsync-compat`.

| Property | Default | Meaning |
|----------|---------|---------|
| `enabled` | `false` | Master switch. Nothing of the module is registered when false. |
| `schema` | `cexplorer` | Schema that holds the views and side tables. |
| `watch.addresses` | empty | Bech32 addresses whose outputs are tracked. |
| `watch.policies` | empty | Policy ids (hex) whose assets are tracked. |
| `name-holder-indexes` | empty | db-sync index names to create on an empty table, for clients that look them up in `pg_indexes`. |
| `worker.batch-blocks` | `500` | Blocks the worker processes per batch. |
| `worker.retry-backoff` | `30s` | First retry delay after a failure; doubles, capped at 10 minutes. |
| `lag.alert-blocks` | unset | Lag in blocks above which health reports it; unset means half the security parameter. |

The module's own migrations live in `db/dbsync-compat/postgresql` and run only when the module is enabled.
