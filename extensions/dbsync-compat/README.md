# DB-Sync Compat Extension

Keeps a [cardano-db-sync](https://github.com/IntersectMBO/cardano-db-sync) 13.7 compatible schema current from the
yaci-store tables, so a client that reads db-sync can read yaci-store instead. The schema is a set of views over
yaci-store's own tables plus a few small side tables that a background worker keeps up to date, after each yaci-store
block transaction has committed.

**PostgreSQL only.** Off by default.

> Enabling the module builds large indexes on yaci-store's tables in the background, and the first catch-up of the
> side tables can take a long time on a synced mainnet database. Plan for the extra disk and I/O.

> **Not yet measured on mainnet.** A first catch-up or a watch-list backfill reads every output and input in each
> batch's block range, so on a synced mainnet database it competes with yaci-store's sync and readers for the database.
> On preprod (5.3M blocks) it took 47 minutes at under one core. Set `worker.batch-pause` to throttle it (see
> [Worker](#worker)), and watch the database's load when enabling it on mainnet.

## Supported db-sync subset

Column names and types match db-sync 13.7 exactly, because some clients decode them strictly.

| Table | Columns |
|-------|---------|
| `block` | `id`, `hash`, `epoch_no`, `slot_no`, `epoch_slot_no`, `block_no`, `time`, `tx_count` |
| `tx` | `id`, `hash`, `block_id`, `block_index`, `valid_contract` |
| `tx_out` | `id`, `tx_id`, `index`, `address`, `value`, `data_hash`, `consumed_by_tx_id` (watched outputs only) |
| `tx_in` | `id`, `tx_in_id`, `tx_out_id`, `tx_out_index`, `redeemer_id` (spends of watched outputs only) |
| `ma_tx_out` | `id`, `quantity`, `tx_out_id`, `ident` (watched assets only) |
| `multi_asset` | `id`, `policy`, `name`, `fingerprint`, `unit` |
| `tx_metadata` | `tx_id`, `key`, `json` |
| `epoch_param` | `epoch_no`, `max_tx_size`, `nonce` |
| `datum` | `id`, `hash`, `value`, `bytes`, `cbor_md5` |

Ids are synthesized from chain position: `block.id` is the block number, `tx.id = block << 36 | tx_index << 24`,
`tx_out.id = tx.id | output_index << 12`, `ma_tx_out.id = tx_out.id | position` (position is 1-based among the
non-lovelace entries of the output). `tx_index` always comes from yaci-store's `transaction` row of the same
transaction, never from `address_utxo`, `transaction_metadata` or `assets`.

Differences from db-sync to know about:

- `tx_in.id` is the spending tx's id, so it is **not unique per row**: every input of one transaction has the same
  `id` (db-sync numbers each input). Join on `tx_in_id`, `tx_out_id` and `tx_out_index`, not on `id`.
- As in db-sync, an invalid transaction's collateral-return output is in `tx_out` (and its watched assets in
  `ma_tx_out`), and its collateral inputs count as consumed by it (`tx_out.consumed_by_tx_id`, `tx_in`).
- `tx_out.consumed_by_tx_id` is the spend the worker recorded (the `tx_in` rows), so like `tx_in` it shows spends up
  to the worker's checkpoint only; `consumed_by_tx_id = x` is an index lookup.
- `tx_out` lists **watched outputs only**, as `ma_tx_out` and `tx_in` do: outputs at a watched address or holding a
  watched asset. Every other output is absent, so a client must only ask for outputs of what it watches. The ids are
  stored per output by the worker (side table `watched_output`), so `tx_out.id = x`, `tx_out.tx_id = x` and the
  bounds lookups (`tx_id <= x ORDER BY tx_id DESC LIMIT 1`) are index lookups. Every `tx_in` row's spent output is in
  `tx_out`.
  A bounds lookup therefore returns the nearest *watched* output, not an output of the boundary transaction: the
  `tx_out` and `tx_in` bounds can be looser than db-sync's (an earlier low bound, a later high bound) but never
  tighter, so a range filter on them never drops a watched row.
- `V1__schema.sql` changed during development; a database that applied an earlier draft must drop the schema
  (and its `dbsync_compat_schema_history` table) and start again. Applying V1 deletes the worker's leftover
  checkpoint (the `dbsync_compat` row of yaci's `store_state`) in the same transaction, so the worker starts again
  from block 1 instead of resuming over empty side tables; an install that fails keeps it.
- Byron epoch boundary blocks (mainnet has 175) share their number with the previous epoch's last block, one slot
  later. `block` lists one block per number, the lowest-slot one, so `block_no` and `id` are unique; the epoch
  boundary blocks are not listed, nor is the genesis one (Byron block 0); db-sync lists them with `block_no` NULL.
  They have no transactions. A batch ending on such a number covers both rows and checkpoints its highest-slot row;
  a checkpoint is on yaci's chain while yaci has a row with its number and hash, so a checkpoint taken at the main
  block before yaci commits the epoch boundary block stays valid.
- `block.tx_count` is yaci-store's `no_of_txs`, which yaci-store records as 0 for every Byron block (mainnet: all
  4.49M Byron blocks), so `tx_count` is 0 for Byron blocks where db-sync counts their transactions. Shelley and
  later blocks match. midnight-node never reads Byron blocks.
- Genesis transactions (yaci-store's block `-1`) have no `tx_index`, so their `tx.id` is NULL; db-sync gives them
  ids. Genesis outputs are never in `tx_out` (the worker processes blocks from 1).

## Preconditions

The views and the worker read yaci-store's own tables, so the stores that write them must be on, with full history:

| yaci-store store | Tables read | For |
|------------------|-------------|-----|
| blocks (`store.blocks.enabled`) | `block` | `block`, the rollback check, the epoch nonce |
| transaction (`store.transaction.enabled`) | `transaction` | `tx` |
| utxo (`store.utxo.enabled`) | `address_utxo`, `tx_input` | `tx_out`, `tx_in`, `ma_tx_out` |
| assets (`store.assets.enabled`) | `assets` | `multi_asset` |
| script (`store.script.enabled`) | `datum` | `datum` of watched outputs |
| metadata (`store.metadata.enabled`) | `transaction_metadata` | `tx_metadata` |
| epoch (`store.epoch.enabled`) | `epoch_param` | `epoch_param`, and the extra entropy of the epoch nonce before Babbage |

- **No pruning.** `store.utxo.pruning-enabled` and `store.transaction.pruning-enabled` must be false (their default):
  pruned outputs and transactions disappear from the views, and a watch-list backfill could not find them.
- **History from genesis.** The epoch nonce evolves from the Shelley genesis over every block since, so yaci-store
  must have synced from the chain start (`store.cardano.sync-start-slot` unset). On a database whose history starts
  later, the batch that would write the first `epoch_nonce` row fails, and the worker retries it with that reason
  (`RETRYING`, health `DEGRADED`) instead of writing wrong nonces.
- **No `tx_index` or `datum.slot` backfill needed.** yaci-store added `address_utxo.tx_index`,
  `transaction_metadata.tx_index`, `assets.tx_index` and `datum.slot` without a backfill, so a database synced before
  those versions has NULLs there. The module never reads them: ids take `tx_index` from the `transaction` row of the
  same transaction, and a datum's first-seen slot is the slot of the transaction that created it
  (`datum.created_at_tx`), or `datum.slot` when yaci-store rolled that transaction back (it never rolls back datum
  rows); a datum with neither counts as known from the start. What it does read must be filled: `transaction.tx_index` on every row outside genesis, and
  `datum.created_at_tx`; yaci-store has always written both. After building its indexes the worker checks for NULLs
  there (on `cx_tx_id` and `cx_datum_created_at_tx`) and advances nothing while any exist: it reports `RETRYING`, with
  a health `reason` naming the table and column, and continues on its next retry once they are filled.
- **yaci-store's `create-index.sql` indexes.** yaci-store ships these in its `create-index.sql` (run after the
  initial sync), not in a migration, and the extension does not build them:
  - `idx_address_utxo_owner_addr`: the address lookups and the watch-list batches and backfill;
  - `idx_transaction_block`: the consumer's bounds, registration and asset queries (transactions of a block);
  - `idx_txn_metadata_tx_hash`: `tx_metadata` lookups by `tx_id`.

  Health reports `DEGRADED` while any of them is missing, naming it (see below).
- **Disk and I/O** for the `cx_*` indexes the worker builds on yaci-store's tables: `cx_block_no` and `cx_block_hash`
  on `block`, `cx_tx_id` and `cx_tx_hash` on `transaction`, and `cx_datum_created_at_tx` on `datum`. None is on
  `address_utxo`. An install that already has an index on `datum (created_at_tx)` under another name can drop one of
  the two after the build. An install where an earlier version of the module, or a prototype, built
  `cx_tx_out_tx_id`, `cx_tx_out_id`, `cx_tx_metadata_tx_id` or `cx_tx_out_tx_hash` can drop them: nothing uses them
  any more.
- PostgreSQL only.

## Consumer settings

The role the consumer (the db-sync client reading `schema`) connects as **must** run with incremental sort off:

```sql
ALTER ROLE <consumer> SET enable_incremental_sort = off;
```

It applies to the role's new sessions (reconnect, or restart the consumer's pool). Where the consumer has no role of
its own, set it on its connection instead: libpq `options='-c enable_incremental_sort=off'` in the connection string,
or `options=-c%20enable_incremental_sort%3Doff` in a JDBC URL.

A consumer may also require TLS to the database: midnight-node 2.1.300 refused a plaintext connection on preview,
so enable `ssl` on yaci-store's PostgreSQL server before pointing such a consumer at it.

Why the incremental sort setting: the consumer prepares its statements, so PostgreSQL plans them as generic plans. Queries such as
`token_utxo_for_epoch` and `governance_body_utxo` end in `ORDER BY block_no DESC ... LIMIT 1`. With incremental sort
on, the planner can choose Limit, Incremental Sort (presorted on `block_no`), over `cx_block_no` read backward from
the tip. Its LIMIT discounts the walk's cost by the join rows it expects, so the more rows it expects for a token,
the cheaper the walk looks, whether or not the token has any UTxO up to the asked epoch. On preview (5M blocks) one
such lookup read 3.7M blocks and took 746 s for 0 rows. With the setting off, the same generic plan starts from the
watched outputs of the token and took 25 ms; a token with 4,872 UTxOs took 130 ms. Fresh statistics alone did not
change the plan.

Do **not** set it database-wide (`ALTER DATABASE ... SET`, or in `postgresql.conf`): yaci-store and other readers
share the database, and their plans may rely on incremental sort.

## Properties

All under `store.dbsync-compat`.

| Property | Default | Meaning |
|----------|---------|---------|
| `enabled` | `false` | Master switch. When false nothing of the module is registered (no worker, migrations, health contributor or status order): only these properties are bound. |
| `schema` | `cexplorer` | Schema that holds the views and side tables. |
| `watch.addresses` | empty | Bech32 addresses whose outputs are tracked. |
| `watch.policies` | empty | Policy ids (hex) whose assets are tracked. |
| `name-holder-indexes` | empty | db-sync index names to create on an empty table, for clients that look them up in `pg_indexes`. |
| `worker.batch-blocks` | `500` | Blocks the worker processes per batch. |
| `worker.batch-pause` | `0s` | Pause after each batch while at least a full batch is still behind, so a backfill leaves the database to yaci-store and its readers part of the time. Never used within a batch of the tip; changing it needs a restart. |
| `worker.retry-backoff` | `30s` | First retry delay after a failure; doubles, capped at 10 minutes. |
| `lag.alert-blocks` | unset | Lag in blocks at which health turns `DEGRADED`; unset (or not positive) means half the network's security parameter, from yaci-store's genesis config: 1080 on mainnet and preprod, 216 on preview. |

The module's own migrations live in `db/dbsync-compat/postgresql` and run only when the module is enabled.

An invalid value (a `schema` or name-holder index name that is not a plain lowercase identifier, a policy id that is
not 56 hex characters) fails no bean and never stops yaci-store from starting: the worker reports it as its error
(`RETRYING`, health `reason`) and retries. Blank entries in the watch lists are ignored.

## Worker

One background thread keeps the side tables current; it never runs inside yaci-store's block transaction and never
stops yaci-store's sync. It starts once yaci-store has started (after yaci-store's own migrations) and, in a loop:

1. takes a PostgreSQL session advisory lock (keyed by `schema`), so only one yaci-store instance on the database
   works; the others report `STANDBY` and take over when the lock frees. The lock lives on a session, so the active
   instance holds **one connection of yaci-store's pool for as long as the worker runs** (and takes a second one
   while a batch runs); size the pool with that in mind. A standby takes a connection only for each short attempt;
2. once per process, validates the configuration, claims the checkpoint row (`store_state` row `dbsync_compat`,
   whose `data.schema` names the schema that owns it) and installs the module's schema (its own Flyway history table
   `dbsync_compat_schema_history` in `schema`). The checkpoint is one row per database, so a database holds **one
   dbsync-compat schema**: a worker configured with a second `schema` stops here, before installing anything, and
   reports the owner in health without writing the row. To move to another schema, drop the old one and delete
   that row. A failure here (an invalid value, a missing privilege, foreign
   objects in `schema` that Flyway refuses to migrate over) is retried like any other and shown in health; it never
   fails yaci-store's startup;
3. builds the `cx_*` indexes (`CREATE INDEX CONCURRENTLY`) and advances nothing until they exist. Then, once per
   process and never as a gate, it runs `ANALYZE` on `block` and `transaction` when their expression indexes have
   no statistics yet (autovacuum gathers them only after a tenth of a table changes). `datum` needs none:
   `cx_datum_created_at_tx` indexes a plain column, so `datum`'s own column statistics cover it. This is hygiene for the
   planner's estimates of `tx.id = x` and `block_no` lookups; it does not keep the consumer's queries off the chain
   walk, which is what the consumer setting below is for. Each `ANALYZE` runs in its own transaction with
   `lock_timeout` 5 s: when a lock is held elsewhere it is tried again on a later iteration, at most once a minute,
   and the worker carries on meanwhile. pg_stats shows an index's expression statistics only to the index's owner,
   and PostgreSQL skips `ANALYZE` of a table the role does not own, so when the datasource's role does not own
   `block` and `transaction` the worker does not try at all; run `ANALYZE` on them as their owner instead. Health
   shows the outcome (`expressionStatistics`, below);
4. once per process, checks the `transaction.tx_index`/`datum.created_at_tx` precondition above, and advances
   nothing until it holds;
5. checks its checkpoint (`store_state` row `dbsync_compat`) against yaci-store's block hashes and rolls the side
   tables back to the fork point if they differ;
6. if the watch list changed since the side tables were built, brings them to the new list (see below; state
   `BACKFILLING`), before anything advances;
7. processes the next `worker.batch-blocks` blocks, never past yaci-store's committed block (`cursor_`), in one
   transaction with the checkpoint. The batch first locks the stored checkpoint and requires it to be the one the
   batch started from, so an instance that lost the lock can never move it backwards;
8. loops at once while behind (or, while at least a full batch is still behind, after `worker.batch-pause`); at
   yaci-store's block it sleeps until yaci-store commits a block or a rollback, or for
   5 seconds.

A failed iteration is retried from the same checkpoint after `worker.retry-backoff` (doubling, capped at 10 minutes),
with the error in `store_state.data.lastError` and `store_state.status = 'RETRYING'` until the next success. A
rollback by yaci-store during a batch, a checkpoint another instance moved, and PostgreSQL serialization failures, are
retried at once, up to 10 times in a row; after that they back off like any other error. Only the instance holding the lock writes `store_state`.

## Watch-list changes

The side tables hold rows only for the watched addresses and policies. The list they were built for is stored in
`store_state.data.watchList`, with its SHA-256 in `data.watchFingerprint` (addresses trimmed, policy ids lowercase,
both sorted, duplicates dropped, so order and case do not count as a change). When the configured list differs, the
worker, before advancing, in one transaction that holds the checkpoint row:

- **removed identifier:** deletes the `ma_tx_out` rows of a removed policy, then the `tx_out` rows (`watched_output`)
  of outputs that are neither at a watched address nor hold a watched asset any more, and the `tx_in` rows of their
  spends. Datums stay; `multi_asset` is global and stays.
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

`epoch_param` lists the Shelley-era epochs only, as db-sync does: yaci-store also keeps a row with empty params for
every Byron epoch (preprod 0-3, mainnet 0-207), which the view leaves out.

- The first Shelley epoch's nonce is the Blake2b-256 hash of the Shelley genesis file, read from yaci-store's
  `store.cardano.shelley-genesis-file`, or yaci-store's bundled file for mainnet, preprod, preview and sanchonet when
  unset. The file is read when the first nonce row is due: on another network without the property, that batch fails
  and is retried with the reason in health.
- The first row also needs yaci-store's history to start at the chain start (see Preconditions).
- Epochs before Babbage combine the extra entropy of yaci-store's `epoch_param` (mainnet epoch 259). A batch that
  reaches such an epoch before yaci-store has written its `epoch_param` row fails and is retried.

## Health and metrics

Health contributor `dbsyncCompat` (in `/actuator/health`). Lag is yaci-store's committed block (`cursor_`) minus the
checkpoint, read from the database, so it keeps growing while the worker is stuck.

| Status | When |
|--------|------|
| `UP` | The worker is `CURRENT` and the lag is below `lag.alert-blocks`. |
| `UP`, `role: standby` | Another instance holds the worker lock; this one is passive and reports nothing about the active one's progress, unless one of yaci-store's `create-index.sql` indexes is missing (then `DEGRADED`, as below). |
| `DEGRADED` | The worker is `BUILDING_INDEXES`, `BACKFILLING`, `CATCHING_UP` or `RETRYING` (for `RETRYING` the `reason` carries the error: an invalid configuration, a failed schema install, an unmet precondition, a failed batch); the lag is at or over `lag.alert-blocks`; the lag cannot be read; or one of yaci-store's `create-index.sql` indexes the module needs (`idx_address_utxo_owner_addr`, `idx_transaction_block`, `idx_txn_metadata_tx_hash`) is missing (the `reason` detail names them). |

Details: `state`, `role` (`active` or `standby`), `checkpointBlock`, `cursorBlock`, `lagBlocks`, `lagAlertBlocks`,
`yaciIndexes` (`PRESENT`, `MISSING` or `UNKNOWN`), `missingYaciIndexes` when any is missing, and when set `lastError` (the last failed iteration's error, kept in memory, so it is there even
before the instance first wrote `store_state`) and `reason`. On the active instance, `expressionStatistics` says
whether the `cx_*` expression indexes have their statistics: `UNKNOWN` (not tried yet), `PRESENT`, `PENDING` (a lock
held elsewhere; tried again later), `NOT_OWNER` (the role does not own `block`/`transaction`; never tried) or
`FAILED` (not tried again until restart). When it is not `PRESENT`, `expressionStatisticsWarning` says why. It never
changes the status.

The contributor never reports `DOWN` and never throws: a lagging extension must not fail yaci-store's readiness and get
it restarted. When the module is enabled it registers `DEGRADED` in the aggregator order below `UP`
(`management.endpoint.health.status.order=DOWN,OUT_OF_SERVICE,UP,DEGRADED,UNKNOWN`), so the overall status stays `UP`
(HTTP 200) while `dbsyncCompat` shows `DEGRADED`. An application that sets that property itself keeps its own order
and should list `DEGRADED` in it. Alert on the metric, or on the component's status, not on the overall status.

Each health call or scrape reads the cursor and the checkpoint at most once every 5 seconds; yaci-store's
`create-index.sql` indexes are looked up in the catalog at most every 10 minutes while present, every minute while missing.

Micrometer meters (Prometheus names):

| Meter | Type | Meaning |
|-------|------|---------|
| `dbsync_compat_lag_blocks` (`dbsync.compat.lag.blocks`) | gauge | yaci-store's committed block minus the checkpoint. |
| `dbsync_compat_checkpoint_block` (`dbsync.compat.checkpoint.block`) | gauge | Last block the side tables are kept to. |
| `dbsync_compat_errors_total` (`dbsync.compat.errors`) | counter | Failed worker iterations of this process since it started; prompt retries count only once the 10-in-a-row cap makes them back off. |

A gauge that cannot be read reports NaN.

## Snapshots

yaci-store's snapshot export and import cover the tables in yaci-store's own schema, each classified by a spec under
`src/main/resources/snapshot/` of its module. The extension's tables are not among them: they live in their own schema
(`schema`), are created by the extension's own migrations only when it is enabled, and some share a name with a
yaci-store table (`datum`, `epoch_nonce`), which the spec registry, keyed by unqualified table name, would refuse. So
the module ships no snapshot spec. Its checkpoint is the `store_state` row `dbsync_compat`, and `store_state` is not
restored (`store-state.yml`), so a restored store has no checkpoint.

After restoring a snapshot, drop the extension's schema if the database still has one (`DROP SCHEMA cexplorer
CASCADE`, or your `schema`) before starting with the module enabled: the worker then installs it again and rebuilds
the side tables from yaci-store's tables, block 1 onward.
