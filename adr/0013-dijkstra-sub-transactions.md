# ADR 0013. Store applied Dijkstra sub-transactions in the transaction table

Use one `transaction` row for each top-level transaction and one for each
applied child. The child owns its outputs. The enclosing transaction
occupies one position in the block and pays the fee once.

## Status

[The maintainers chose the single-table model][decision] on December 22,
2026. This draft incorporates [Huy's analysis of ordering and recovery][review].
The implementation is under review in [core and UTxOs][core],
[certificates and governance][certs], and [mint and metadata][mint].
The [integration branch][tracking] is a separate decision.

## Why child identity matters

In the [October 18 Musashi capture][payment], both bodies create output 0.
The receiver's 74 ADA and one unit each of `cardano-c-v4-sub` and
`lace-v4-sub` belong to the child. A later spend must name the child's
hash and output index 0.

| Body | BLAKE2b-256 of the original encoded body |
| --- | --- |
| Parent | `dac250a5629c8b6f5d76349588ae5b7fd1762ca6523057748d5aa14762682b94` |
| Child | `5d76e2e95326df264b9772a1b097957f8eb6a18e7333ab446bac8bb7bfdb92cb` |

The captured block is 59,625 at slot 1,338,003, before the December 4
reset. Its hash is
`edc27b0fca90ac28247d3c469c123dedeaf07eb9015eaa0c050ac904c56d4d30`.
RC1 indexed the parent on adoption and replay but missed the
child's output both times. Use the [captured bytes][fixture] to reproduce
the payment across resets.

[Store's hash lookup][lookup] and the [last step of Blockfrost address
history][history] read `transaction`. With a separate child table, that
step can lose a payment already visible in the receiver's balance. A
child also has its own inputs, outputs, witnesses, and optional auxiliary
data. Ordinary rows let Store reuse the mappings for those fields.

## Identity and placement

Add nullable `parent_tx_hash` and `sub_tx_index` to `transaction`. Index
`parent_tx_hash` for lookup of a parent's children. Both fields are null
for top-level rows, including Conway transactions. For each applied child,
store its own `tx_hash`, the enclosing hash, and its zero-based position in
the encoded collection at body key 23. Copy the enclosing block, slot,
and `tx_index` to the child. Keep each body's effects under its own hash.

For block `A, B{C1, C2}, D`, the [ledger applies the children][ledger] in
[encoded order][sequence] before B. The last column illustrates the
required order. The core event layer assigns it once per block.

| Body | `parent_tx_hash` | `tx_index` | `sub_tx_index` | Application order |
| --- | --- | ---: | ---: | ---: |
| A | null | 0 | null | 0 |
| C1 | B | 1 | 0 | 1 |
| C2 | B | 1 | 1 | 2 |
| B | null | 1 | null | 3 |
| D | null | 2 | null | 4 |

Expand children once in the core event layer. Give block consumers the
original top-level list. Give effect writers a consistent ordered view
with identity, parent, position, and the block's validity result. Preserve
the original encoded bytes. A signed envelope alone cannot determine
phase-2 validity.

## Queries and accounting

The same five rows serve different readers. A block listing returns A, B,
and D. A recipient's history includes the child that paid them.

- **Lookup.** Return the child's own details, parent hash, and position
  for a child hash. Return applied children in `sub_tx_index` order for
  the parent. Address and account history must keep each matching hash
  exactly once, including when a page splits siblings. Use a consistent
  order for page selection and rendering when block positions tie.
- **Block counts and fees.** Count and list top-level transactions only.
  Charge the enclosing fee once. A child has no fee field. Audit Store,
  Blockfrost, and Rosetta block listings and fee resolution for this rule.
- **Output totals.** Include every applied output once, including the
  child's 74 ADA. [BlockProcessor][totals] currently walks the enclosing
  bodies. Keep this total separate from the top-level count.
- **Donations.** Preserve each body's own key-22 value. Sum valid rows
  once for the epoch. A valid parent and child donating 1 ADA each
  contribute 2 ADA.
- **Phase-2 failure.** Retain the invalid parent and apply its collateral
  rules, including any collateral return. Skip child rows and all child
  effects, including spends, outputs, mint, withdrawals, certificates,
  governance, and donations.

These example queries use the proposed columns. The first returns one
block position for a batch. The second resolves the original payment while
transaction history is available.

```sql
select tx_hash, tx_index
from transaction
where block_hash = :block_hash and parent_tx_hash is null
order by tx_index;

select t.tx_hash, t.parent_tx_hash, t.sub_tx_index, t.tx_index,
       t.block_hash, o.output_index, o.lovelace_amount
from transaction t
join address_utxo o on o.tx_hash = t.tx_hash
where t.tx_hash = :child_hash and o.output_index = 0;
```

## Rollback, pruning, and repeated certification

Treat `parent_tx_hash` as a logical reference. Store modules can run,
commit, roll back, and prune independently. The design requires no
foreign key or cascading delete.

- **Rollback.** Each store undoes effects above the rollback point. Use
  the recorded slot to remove orphaned transaction rows. Undo spends and
  restore their inputs. Replaying the block reproduces each effect once.
- **Pruning.** [Transaction pruning][pruning] can remove both rows. While
  the child row remains, its parent hash and position are available even
  without the parent row. Once the child row is pruned, the UTxO alone
  guarantees the outpoint and value. Clients cannot assume that parent
  details or the child position remain available. The output stays
  spendable. The same independence applies with the transaction store off.
- **Repeated certification.** Distinguish the body hash, its appearances
  in blocks, and its applied effects. A repeat cannot duplicate an output,
  spend, fee, or donation. Rolling back only the later appearance must
  preserve the earlier application. Coordinate occurrence tracking with
  [the EB provenance proposal][provenance].

## Ordering within a block

Keep the public `tx_index` and each body's certificate indexes unchanged.
Use `ledger_tx_index` on effect tables where the relative order of two
bodies determines the result. In the example above, C1, C2, and B occupy
positions 1, 2, and 3. D still has block index 2. On `transaction`, order by
`tx_index` and then `sub_tx_index` with the parent last in ascending order.
Reverse both keys and the null placement for descending pages.

Compare certificate indexes only within one body. If C1 delegates at
certificate index 6, C2 at 0, and B at 0 for the same stake key, B wins.
If B omits its delegation, C2 wins. Use the same order across tables so
a parent's DRep unregistration supersedes its child's earlier vote.
A later metadata update in the parent also supersedes a child's update.

For data that predates nested transactions, initialize `ledger_tx_index`
from `tx_index`, including when restoring old snapshots. Update the
delegation snapshot index and measure migration time and locks on a
mainnet-sized database before rollout.

## Recovery after a partial write

In [sequential sync][parallel], the block writers and cursor commit
together. In parallel sync, listeners can commit independently. The
cursor advances only after the batch completes. In both modes, the
cursor determines what is complete. An existing transaction row alone
cannot establish that its UTxOs, certificates, or other effects committed.

Record the enclosing block's slot on every child effect. A writer failure
can stop sync with a partial batch still visible until restart. On
[startup][restart], roll back above the last committed cursor, discard
pending in-memory effects, and fetch again. Treat a stopped writer as
unhealthy even if its HTTP endpoint still answers.

To verify recovery, interrupt the [UTxO writer][utxo] and the
[transaction writer][txn] at different commit boundaries. Restart and
compare the rows, spends, and cursor with a clean run. Repeat with the
later block's UTxOs and the earlier block's transactions committed first.
The [core PR][core] reports a PostgreSQL replay and a live interrupted
Musashi sync through block 7,300. Recheck any additional writers in the
same configuration used for deployment.

## Verification

The baseline tests exercise the earlier companion-table projection
on one JDBC connection. They document fixture identity, ordering, and
accounting. The `transaction_child` table, cascading delete, and
parent-first inserts belong to that earlier design. These tests do not
exercise the single-table writers or prove recovery across stores.

On JDK 25, run the baseline with H2. To use PostgreSQL, set
`YACI_NESTED_TEST_JDBC_URL` to a test database that permits temporary
tables. The tests use the session's temporary schema.

```sh
./gradlew :stores:utxo:test --tests '*NestedTransactionRepresentationTest' \
  --tests '*NestedLedgerEffectsTest' --tests '*NestedMusashiSpendTest' \
  --tests '*NestedMusashiOrderTest' --rerun
```

The [donation fixture][golden] spends the same input
`ee155ace…3e25#0` in both bodies. The test forces validity to exercise
decoding and the SQL sum. A ledger-accepted batch with distinct inputs
is still needed to verify the 2 ADA epoch change.

### A child spends another child's output

`NestedMusashiSpendTest` checks the original body hashes, disjoint inputs,
outputs and fees from two public Musashi transactions on December 19.
The fixtures contain the three-element transaction CBOR returned by Yaci
from IO's relay. Both enclosing transactions were valid at block index 0
on the [December 18 reset][reset]. Validity comes from the blocks.

| Block and slot | Parent output 1 | Child output 0 | Total output | Fee |
| --- | ---: | ---: | ---: | ---: |
| [4,978][receive] at 103,248 | 1,941,470 | 52,467,735 | 923,198,513,506 | 1,229,663 |
| [4,980][spend] at 103,288 | 1,500,000 | 44,467,735 | 923,195,375,804 | 1,196,232 |

Values are in lovelace. Total output includes all three parent outputs
and the child's output. At 4,978 the same address receives the parent's
output 1 and the [child's output 0][receipt]. Restrict history to this
block and request one result per page. Expect both distinct hashes once
across two pages, in reverse order when the sort direction changes.

At 4,980 the parent spends the earlier parent's outputs 0 and 2. Its
[child][spender] spends the earlier child's output 0. Roll back to 4,979.
Expect that child output to return with 52,467,735 lovelace, 10,000 BLUB
and 4,846,926 MNGO. The earlier parent's output 1 stays unspent throughout.
Replay 4,980 and check that each spend appears once. These are acceptance
criteria for Store. The fixture test checks the decoded transactions only.

### Children that spend without creating outputs

`NestedMusashiOrderTest` decodes the [first transaction][siblings] in
[block 4,569][sibling-block] at slot 94,153 on the December reset. The
block marks it valid. Its three children each spend a different 6 ADA
input at the same address. Only the middle child creates an output.

| `sub_tx_index` | Child hash prefix | Input | Output |
| ---: | --- | --- | --- |
| 0 | `3c9d2aa9` | `bd4cc655…#6` | None |
| 1 | `966f765c` | `50c06507…#5` | 2.5 ADA and 366,164 STRW units at index 0 |
| 2 | `571f4311` | `d69087bb…#0` | None |

Use encoded order for all three rows. Sorting by hash swaps the last
two children. Walking outputs alone loses two spends. Check that the
four top-level transactions in the block still occupy four positions
and that Store charges this parent's 1,364,452 lovelace fee once.

For each sync mode, check the three spenders and the middle child's
output after a retry. Roll back to 4,568. All three inputs must return
and the new output must disappear. Replay 4,569 and check each effect
once. These writer checks are separate from the decoder test.

### Acceptance cases for the implementation

Start with the captured payment. Exercise the real writers and APIs in
both sequential and parallel sync.

1. Adopt block 59,625 and deliver it again. Expect one applied child,
   one enclosing position, one fee of 192,760 lovelace for this batch,
   and exactly one child output 0 holding 74,000,000 lovelace and both
   tokens. Parent output 0 holds 4,909,991,123 lovelace. Together these
   outputs contribute 4,983,991,123 lovelace to the block output total.
2. Query both hashes, ordered children, and paginated receiver history.
   Check siblings across page boundaries in both directions. Spend the
   child's output in a later transaction. Roll back that spend and check
   that the exact child output and both tokens return.
3. Roll back to 59,624. Verify that both rows and their outputs disappear
   and the original inputs return. Replay 59,625 and repeat the lookups.
   Separately roll back only a later repeat of the same certification.
4. Verify pruning with an unspent child, UTxO-only operation, interrupted
   writes, phase-2 collateral, delegation order, and a child proposal
   followed by a vote. Exercise mint, withdrawals, and snapshot restoration.
   Include a ledger-accepted donation with distinct inputs and verify
   a 2 ADA increase, its removal on rollback, and one increase on replay.
5. Run the Conway control from preprod block 5,013,964 at index 14.
   Expect one top-level row with both new fields null, the original
   10,000 ADA output, and a 200,000-lovelace fee.

[decision]: https://github.com/bloxbean/yaci-store/pull/1493#issuecomment-7942112830
[review]: https://github.com/bloxbean/yaci-store/pull/1493#issuecomment-8031100214
[core]: https://github.com/bloxbean/yaci-store/pull/1524
[certs]: https://github.com/bloxbean/yaci-store/pull/1528
[mint]: https://github.com/bloxbean/yaci-store/pull/1541
[restart]: ../components/core/src/main/java/com/bloxbean/cardano/yaci/store/core/service/StartService.java
[tracking]: https://github.com/bloxbean/yaci-store/issues/1483
[payment]: https://github.com/bloxbean/yaci-store/issues/1425#issuecomment-7409597641
[fixture]: ../stores/utxo/src/test/resources/nested-transaction/musashi-59625.hex
[lookup]: ../stores-api/transaction-api/src/main/java/com/bloxbean/cardano/yaci/store/api/transaction/service/TransactionService.java
[history]: ../extensions/blockfrost/address/src/main/java/com/bloxbean/cardano/yaci/store/blockfrost/address/storage/impl/BFAddressStorageReaderImpl.java
[ledger]: https://github.com/IntersectMBO/cardano-ledger/blob/4c43974d0e1f6e8f7a1baf740ddf90f6afe16e13/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Ledger.hs#L401-L435
[sequence]: https://github.com/IntersectMBO/cardano-ledger/blob/4c43974d0e1f6e8f7a1baf740ddf90f6afe16e13/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubLedgers.hs#L139-L146
[totals]: ../stores/blocks/src/main/java/com/bloxbean/cardano/yaci/store/blocks/processor/BlockProcessor.java
[pruning]: ../stores/transaction/src/main/java/com/bloxbean/cardano/yaci/store/transaction/scheduler/TransactionPruningService.java
[provenance]: https://github.com/bloxbean/yaci-store/pull/1432
[utxo]: ../stores/utxo/src/main/java/com/bloxbean/cardano/yaci/store/utxo/processor/UtxoProcessor.java
[txn]: ../stores/transaction/src/main/java/com/bloxbean/cardano/yaci/store/transaction/processor/TransactionProcessor.java
[parallel]: ../components/core/src/main/java/com/bloxbean/cardano/yaci/store/core/service/publisher/ShelleyBlockEventPublisher.java
[golden]: ../stores/utxo/src/test/resources/nested-transaction/ledger-golden-tx.hex
[reset]: https://github.com/input-output-hk/ouroboros-leios/releases/tag/rc-2026w51
[receive]: ../stores/utxo/src/test/resources/nested-transaction/musashi-w51-4978.hex
[spend]: ../stores/utxo/src/test/resources/nested-transaction/musashi-w51-4980.hex
[siblings]: ../stores/utxo/src/test/resources/nested-transaction/musashi-w51-4569.hex
[sibling-block]: https://kleioscan.com/api/musashi/blocks/4569
[receipt]: https://kleioscan.com/api/musashi/txs/d4b4e00590cc052815db3a42caa7cbd009730ac00920146e44a3e2271c1df95d
[spender]: https://kleioscan.com/api/musashi/txs/54c0e59eb8f215a64f8face0f936535046da29c0e352b6b47c3ab5ab7aece2cf
