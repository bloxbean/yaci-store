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

## Worker

One background thread keeps the side tables current; it never runs inside yaci-store's block transaction and never
stops yaci-store's sync. It starts once the module's schema is installed and, in a loop:

1. takes a PostgreSQL session advisory lock (keyed by `schema`), so only one yaci-store instance on the database
   works; the others report `STANDBY` and take over when the lock frees;
2. builds the `cx_*` indexes (`CREATE INDEX CONCURRENTLY`) and advances nothing until they exist;
3. checks its checkpoint (`store_state` row `dbsync_compat`) against yaci-store's block hashes and rolls the side
   tables back to the fork point if they differ;
4. if the watch list changed since the side tables were built, brings them to the new list (see below; state
   `BACKFILLING`), before anything advances;
5. processes the next `worker.batch-blocks` blocks, never past yaci-store's committed block (`cursor_`), in one
   transaction with the checkpoint;
6. loops at once while behind; at yaci-store's block it sleeps until yaci-store commits a block or a rollback, or for
   5 seconds.

A failed iteration is retried from the same checkpoint after `worker.retry-backoff` (doubling, capped at 10 minutes),
with the error in `store_state.data.lastError` and `store_state.status = 'RETRYING'` until the next success. A
rollback by yaci-store during a batch, and PostgreSQL serialization failures, are retried at once, up to 10 times in
a row; after that they back off like any other error. Only the instance holding the lock writes `store_state`.

## Watch-list changes

The side tables hold rows only for the watched addresses and policies. The list they were built for is stored in
`store_state.data.watchList`, with its SHA-256 in `data.watchFingerprint` (addresses trimmed, policy ids lowercase,
both sorted, duplicates dropped, so order and case do not count as a change). When the configured list differs, the
worker, before advancing, in one transaction that holds the checkpoint row:

- **removed identifier:** deletes the `ma_tx_out` rows of a removed policy, then the `tx_in` rows of outputs that are
  neither at a watched address nor hold a watched asset any more. Datums stay; `multi_asset` is global and stays.
- **added identifier:** backfills its outputs, spends and datums from block 1 up to the checkpoint, with the same
  queries as the batches, in slices of `worker.batch-blocks` blocks (so memory holds one slice's rows at a time), so
  the result is what a run that always watched it would have written.
- stores the new list and fingerprint.

On the first start (nothing processed yet) only the list is stored. The slices all run in a single transaction over the
whole chain up to the checkpoint: on a synced mainnet database adding a policy scans every output and can take a long
time and hold a long transaction; the worker reports `BACKFILLING` meanwhile.

Change the watch list with one instance running. The instance holding the worker lock brings the side tables to its
own list before it advances, so instances configured with different lists undo each other's changes each time the
lock moves between them (for example during a rolling deploy that changes the list).

## Epoch nonce

`epoch_param.nonce` comes from the side table `epoch_nonce`, which the worker fills as it passes each epoch boundary,
in the same transaction as the batch. yaci-store's own epoch-nonce module is not needed: the nonce is computed with the
same algorithm from the VRF outputs yaci-store keeps on every `block` row, and each row stores the evolving, candidate
and last-block nonces the next epoch continues from. The row of epoch E is saved with E's first block, so a rollback
past that block removes it.

- The first Shelley epoch's nonce is the Blake2b-256 hash of the Shelley genesis file, read from yaci-store's
  `store.cardano.shelley-genesis-file`, or yaci-store's bundled file for mainnet, preprod and preview when unset.
- Epochs before Babbage combine the extra entropy of yaci-store's `epoch_param` (mainnet epoch 259). A batch that
  reaches such an epoch before yaci-store has written its `epoch_param` row fails and is retried.
