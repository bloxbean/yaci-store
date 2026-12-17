# ADR 0013. Index Dijkstra sub-transactions by parent and position

## Status

Proposed for review on `main`. Satya will choose the integration branch after
the 3.0.0-beta6 release. [Dijkstra and Leios tracking issue](https://github.com/bloxbean/yaci-store/issues/1483)

## Which transaction owns the payment?

In Musashi block 59,625 at slot 1,338,003, output 0 of child
`5d76e2e95326df264b9772a1b097957f8eb6a18e7333ab446bac8bb7bfdb92cb`
pays 74 ADA and two native tokens. Its parent is
`dac250a5629c8b6f5d76349588ae5b7fd1762ca6523057748d5aa14762682b94`.
Each ID is the BLAKE2b-256 hash of its own original body bytes. RC1 indexed
the parent on adoption, removed it on rollback, and indexed it again on
replay. The child outpoint was missing at each step.
[Original wire and chain evidence](https://github.com/bloxbean/yaci-store/issues/1425#issuecomment-7409597641)

## Proposed representation

Keep one row in `transaction` for each top-level transaction. Add a
`transaction_child` row for each applied child with the parent's hash, the
zero-based position in the encoded body-key-23 collection, and the child's
body hash. Key the relation by parent hash and position. Index the child
hash for reverse lookup. Derive slot, block hash and block transaction
index by joining to the parent. Two children occupy distinct positions
under the same block transaction index.
[Candidate SQL](../stores/utxo/src/test/resources/nested-transaction/transaction_child.sql)

A child owns its inputs and outputs. Consumers identify an output by the
child hash and output index. A successful batch pays its fee once through
the enclosing transaction. On a phase-2 failure, apply the enclosing
transaction's collateral rules and omit all child effects. Capture the
block's validity result with the transaction event. The signed envelope
alone does not carry that result.
[Yaci transaction contract](https://github.com/bloxbean/yaci/blob/613c6ec4a41762597b7d81713369285d35e8e08b/helper/src/main/java/com/bloxbean/cardano/yaci/helper/model/Transaction.java) ·
[CIP-118](https://cips.cardano.org/cip/CIP-0118)

For adoption, write the adopted parent, its child links and corresponding
effects within the same database transaction. Process the children in
their encoded order and apply the parent body once. Keep the block's
transaction count and fee aggregates on the top-level path. When Store
rolls back past the parent, the foreign key removes its child links. The
UTxO rollback removes the orphaned outputs and restores the inputs they
spent. Reapplying the block must recreate each effect once.

### Which certificate is latest?

Within one block transaction, the ledger applies children in encoded order,
then the parent. Certificate indexes restart in each body. To rank the latest
delegation for a stake address, retain the enclosing `tx_index` and the
nullable `sub_tx_index` on each delegation. Sort by slot and transaction
index first. Within that transaction, rank the parent first when reading
newest to oldest, then children by descending position, then certificates
within each body by descending index. An ordinary top-level row has a null
child position. Use the same order wherever two certificate positions are
compared, including deregistrations in the stake snapshot.
[Dijkstra ledger order](https://github.com/IntersectMBO/cardano-ledger/blob/4c43974d0e1f6e8f7a1baf740ddf90f6afe16e13/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Ledger.hs#L401-L435) ·
[Child sequence](https://github.com/IntersectMBO/cardano-ledger/blob/4c43974d0e1f6e8f7a1baf740ddf90f6afe16e13/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubLedgers.hs#L139-L146) ·
[Store's current delegation ranking](https://github.com/bloxbean/yaci-store/blob/7482916a00e1b7c5fbf2b040ff908fe8588ffd24/aggregates/adapot/src/main/java/com/bloxbean/cardano/yaci/store/adapot/snapshot/StakeSnapshotService.java#L109-L126)

### How much reaches the treasury?

Store each body's own donation (key 22) on its row. For the epoch total,
sum donations from valid top-level transactions and their applied children.
The ledger golden example carries 1 ADA in the parent and 1 ADA in its
child. A parent-only sum returns 1 ADA. The proposed query counts both
contributions, preserves the parent's signed amount, and returns 2 ADA on
adoption and replay. A rollback removes the child contribution with its
parent. A phase-2 failure contributes neither amount.
[Ledger golden transaction](https://github.com/IntersectMBO/cardano-ledger/blob/95b369053fd32422695a81fb7d5289d6dd35eee2/eras/dijkstra/impl/golden/tx.cbor) ·
[Child donation and validity](https://github.com/IntersectMBO/cardano-ledger/blob/4c43974d0e1f6e8f7a1baf740ddf90f6afe16e13/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubUtxo.hs#L253-L262) ·
[Parent donation](https://github.com/IntersectMBO/cardano-ledger/blob/4c43974d0e1f6e8f7a1baf740ddf90f6afe16e13/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs#L421-L425) ·
[Candidate queries](../stores/utxo/src/test/resources/nested-transaction/ledger-effects.sql)

### Look up a child output

A lookup of the 74 ADA output can resolve its enclosing block in one join.

```sql
select child.child_index, parent.tx_hash as parent_hash,
       parent.block_hash, output.lovelace_amount
from transaction_child child
join transaction parent on parent.tx_hash = child.parent_tx_hash
join address_utxo output on output.tx_hash = child.child_tx_hash
where child.child_tx_hash = '5d76e2e95326df264b9772a1b097957f8eb6a18e7333ab446bac8bb7bfdb92cb'
  and output.output_index = 0;
```

## Comparison with db-sync

The experimental `dijkstra-0-0` tag stores an applied child in its normal
transaction table and points it to the parent. This makes a child available
to existing per-transaction joins. Adopting that design in Store would
require auditing every transaction listing, aggregate and event consumer
that assumes a row represents a top-level transaction. The companion
relation preserves that contract and requires child-aware detail and history
queries. Both designs can preserve the child's outpoint identity.
[db-sync block insertion](https://github.com/IntersectMBO/cardano-db-sync/blob/8b548af13f62785ced9fd1daeb6f1dca6e278447/cardano-db-sync/src/Cardano/DbSync/Era/Universal/Block.hs#L111-L124) ·
[db-sync child fee and effects](https://github.com/IntersectMBO/cardano-db-sync/blob/8b548af13f62785ced9fd1daeb6f1dca6e278447/cardano-db-sync/src/Cardano/DbSync/Era/Shelley/Generic/Tx/Dijkstra.hs#L138-L184)

## Run the representation tests

The test reads the captured CBOR with the published era-aware Yaci decoder.
It loads Store's transaction and UTxO table definitions and adds the proposed
relation in a test database. It checks the 74 ADA payment through adoption,
duplicate delivery, rollback and replay, its single top-level fee, the
failure case, and child ordering in a second fixture. A Conway control
uses the original 120-byte body at index 14 of preprod block 5,013,964.
It retains the 10,000 ADA output and the 200,000-lovelace fee.
[Musashi parent bytes](https://github.com/bloxbean/yaci/blob/613c6ec4a41762597b7d81713369285d35e8e08b/core/src/test/resources/block/dijkstra/kleioscan-musashi-dac250a5.txt) ·
[Two-child fixture](https://github.com/bloxbean/yaci/blob/613c6ec4a41762597b7d81713369285d35e8e08b/core/src/test/resources/block/dijkstra/rc-2026w42-v4-sub-witness.txt) ·
[Preprod block](https://github.com/bloxbean/yaci/blob/613c6ec4a41762597b7d81713369285d35e8e08b/core/src/test/resources/block/preprod5013964.txt)

Run on JDK 25. The default uses an in-memory H2 database. To exercise
PostgreSQL, set `YACI_NESTED_TEST_JDBC_URL` to a test JDBC URL with
permission to create temporary tables and rerun the same command. The
PostgreSQL test uses only the session's temporary schema.

```sh
./gradlew :stores:utxo:test --tests '*NestedTransactionRepresentationTest' --tests '*NestedLedgerEffectsTest' --rerun
```

The ledger-effects tests use Store's staking and transaction schemas.
Synthetic delegations demonstrate when sorting only by certificate index
selects the wrong pool. The donation test decodes the ledger golden CBOR,
checks duplicate delivery, rollback, replay and phase-2 failure, and
preserves an earlier epoch's ordinary donation.

## Decisions before integration

- Should Store use this companion relation or represent each child as a
  transaction row? Which child lookup and address-history response should
  downstream users receive?
- How should Store retain placement when a later certification repeats a
  hash and only the later block rolls back? Decide the query semantics for
  multiple occurrences before adding uniqueness on the child hash.
- The executable projection covers identity, ordinary outputs, parent
  fees, delegation ordering and treasury donations. Before enabling child
  effects, exercise input restoration, multi-asset history, collateral,
  mint, withdrawals, scripts and governance
  with their Store writers. Check sequential and parallel sync, existing
  Conway queries, pruning and snapshot restoration on the chosen branch.
  [Indexing requirements](https://github.com/bloxbean/yaci-store/issues/1437) ·
  [Related EB provenance proposal](https://github.com/bloxbean/yaci-store/pull/1432)
