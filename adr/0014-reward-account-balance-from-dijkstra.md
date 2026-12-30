# ADR 0014: Reward Account Balance from Dijkstra on

## Status

Proposed. Complements ADR 0013 ([#1493](https://github.com/bloxbean/yaci-store/pull/1493)), which
covers how sub-transactions are stored. Issue: [#1438](https://github.com/bloxbean/yaci-store/issues/1438).

## Date

2026-12-30

## Context

Dijkstra ([CIP-159](https://cips.cardano.org/cip/CIP-0159)) changes what can happen to a reward account:

- A transaction or sub-transaction can pay into it directly. This direct deposit creates no UTxO.
- A withdrawal can take a part of the balance, or zero. Before Dijkstra it always took all of it.
- A sub-transaction and its parent can both withdraw from the same account in one block.

Yaci Store does not store direct deposits or the withdrawals of sub-transactions. It also computes the
balance as "the rewards after the last withdrawal", which is wrong once a withdrawal can leave something
behind:

| Epoch | Event | Balance on chain | Rewards after the last withdrawal |
|---|---|---:|---:|
| before Dijkstra | reward of 70 | 70 | 70 |
| before Dijkstra | withdrawal of 70 | 0 | 0 |
| before Dijkstra | reward of 50 | 50 | 50 |
| Dijkstra | direct deposit of 10 | 60 | 50 |
| Dijkstra | sub-transaction withdraws 20 | 40 | 0 |
| Dijkstra | its parent withdraws 15 | 25 | 0 |

The error reaches the stake snapshot, the DRep distribution, the account API and reward pruning.

## Decision

### D1: One balance rule, split at the first Dijkstra epoch

    balance = rewards after the last withdrawal before Dijkstra
            + direct deposits
            - withdrawals from the first Dijkstra epoch on

"Rewards" are pool rewards, refunds, instant rewards and `reward_rest`. Each reader keeps its own epoch
cutoff for them. Before Dijkstra the result is the same as today, also when the withdrawn rewards were
pruned.

The split is by epoch. The `start_slot` in the `era` table can be stale after a rollback at the fork, but
its epoch is still right, because an era starts at an epoch boundary.

The rule does not need the order of movements inside a block (see open question 2).

### D2: Direct deposits get their own table

`direct_deposit` is in the transaction store, next to `withdrawal`, and has the same columns. The key is
`(address, tx_hash)`, with the hash of the sub-transaction for its own deposits. It is rolled back by slot
and has an analytics exporter and a snapshot specification. An invalid transaction adds no rows, and
neither do its sub-transactions.

| Rejected | Why |
|---|---|
| Negative rows in `withdrawal` | One transaction can deposit to and withdraw from the same account, which the key `(address, tx_hash)` does not allow. Withdrawal lists and counts would also show deposits. |
| A new type in `reward_rest` | It has no transaction hash, and it belongs to AdaPot, which is optional. |
| One signed table for all movements | It would replace `withdrawal`, with a migration of existing data and changes for every reader. |

### D3: `stake_address_balance` stays UTxO only

#1438 suggests adding deposits to it. The stake snapshot and the other readers already add the reward
account balance to `stake_address_balance`, so a deposit would count twice.

### D4: Reward pruning uses only withdrawals before Dijkstra

A later withdrawal does not show which rewards are gone. Even a withdrawal of zero would delete all
earlier rewards under the current rule. Rewards that have only withdrawals from Dijkstra on are kept.

## Consequences

- **Existing databases.** An instance that indexed Dijkstra blocks with an earlier version has missed
  deposits and withdrawals. It must roll back to before the fork and sync again. A migration cannot
  restore them. If reward pruning was on, it may also have deleted rewards that still count.
  Rolling back to the fork does not restore those. Such an instance needs a backup from before the fork, or
  a sync from before the oldest deleted reward.
- **Reward table size.** With pruning on, `reward` grows from Dijkstra on. A stored balance per account
  at some epoch would make pruning possible again. That can be a later change.
- **Snapshots.** A catalog from an earlier version has no `direct_deposit` relation. The export refuses
  until the analytics store has exported it for every past day.
- **Pool live stake.** The Blockfrost pool endpoints use the last stake snapshot for an account whose UTxO
  balance has not changed since. A deposit to such an account shows up only after the next snapshot. New
  rewards already behave this way.
- **Not covered.** Account balance intervals, and endpoints that list direct deposits.

## Open questions

Neither affects any balance.

1. **What should the "available rewards" endpoints return after a partial withdrawal?** The ledger does not
   say which rewards were taken. The proposal is to count the oldest rewards as withdrawn first, so the
   endpoints keep working. The alternative is to deprecate them in favour of the withdrawable amount and the
   list of movements.
2. **Should `withdrawal` and `direct_deposit` have `ledger_tx_index`?** A sub-transaction and its parent
   have the same `slot` and `tx_index`, so these columns cannot order their rows. With `ledger_tx_index`, as
   in the certificate and governance tables ([#1528](https://github.com/bloxbean/yaci-store/pull/1528)), an
   account history could list them in ledger order. Stable paging does not need it: `tx_hash` can break the
   tie. The cost is one more column in both tables and a backfill of `withdrawal`, where rows older than the
   `tx_index` column have no position to copy. Adding it later is harder: the rows of sub-transactions would
   then need their position from `transaction`, which can be pruned.

## Verification

- Partial, zero and repeated withdrawals; a deposit-only account; a sub-transaction and its parent in one
  block; an invalid parent; rollback.
- Snapshots of epochs before Dijkstra are the same with and without the fork.
- Still to do: compare stake and DRep amounts with a node on a public Dijkstra network.
