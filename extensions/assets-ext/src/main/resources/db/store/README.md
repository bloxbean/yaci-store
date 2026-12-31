# assets-ext schema

Flyway migrations for the `assets-ext` extension, one file per supported SQL dialect:
[`h2`](h2), [`mysql`](mysql), [`postgresql`](postgresql). The three dialects describe
the same schema — the differences are type names (`TEXT` ↔ `LONGTEXT`, `JSONB` ↔ `JSON`),
identifier quoting, and a `TIMESTAMP` nullability quirk on MySQL.

Optional indexes are declared in `components/dbutils/src/main/resources/asset-ext-index.yml`
and are NOT applied automatically. Apply them once the initial sync reaches chain tip:
`apply-optional-indexes --indexes asset-ext-index` in the admin CLI.

A token that breaks its CIP is **indexed and served as written**, with the list of what is wrong in the
`validation_errors` column of its row (see below); it is not dropped. The text columns therefore hold what is on-chain or in the
registry, without a length cap (the CIP limits are reported as validation errors). `V0_1700_1` created them with the CIP bounds,
`V0_1700_2` widened them to `TEXT` and added `validation_errors`. A datum is at most one transaction (16 KB), so these stay bounded.

---

## `cip26_metadata` — CIP-26 off-chain GitHub registry

One row per `subject` (a single CIP-26 entry). Bundles metadata, logo, and a catch-all
JSON column. Historically this was three tables (`ft_offchain_metadata`,
`ft_offchain_logo`, `off_chain_sync_state`); the logo was folded in and the sync_state
renamed to `cip26_sync_state` below.

The CIP-26 limits (name 50, ticker 2–9, url 250, description 500 characters, the `cf-tokens-cip26` validator in
[`cf-token-metadata-registry`](https://github.com/cardano-foundation/cf-token-metadata-registry)) are checked by
`Cip26MetadataValidator`, which reports what an entry breaks in `validation_errors`; the entry is stored as written. Only an entry
whose `subject` cannot be a key, or a logo far beyond any real size, is dropped, with a warning.

| Column | Type | Bound / Rationale |
|---|---|---|
| `subject` | `VARCHAR(120)` PK | policyId (28 B) + optional assetName (0–32 B), hex-encoded, **lower case** (a registry file named in upper case is stored under its lower-case subject). CIP-26 spec: 56–120 chars. |
| `policy` | `TEXT` | CIP-26 `policy` is a base16 CBOR-encoded phase-1 monetary script (a native script), **not** the 28-byte policyId hash (that lives in the first 56 hex chars of `subject`). The spec places no upper bound; real entries with time-locked or k-of-n multisig scripts routinely exceed 200 hex chars (MCOS 216, Incy 586). An earlier `VARCHAR(120)` caused PostgreSQL to reject such entries; `Cip26MetadataService` caught the exception, logged ERROR, and skipped the row — entries were silently dropped with a log line. **Do not cap.** |
| `name` | `TEXT` | CIP-26 says at most 50 characters; a longer one is stored and reported. |
| `ticker` | `TEXT` | CIP-26 says 2–9 characters; stored as written, reported otherwise. |
| `url` | `TEXT` | CIP-26 says at most 250 characters; stored as written, reported otherwise. |
| `description` | `TEXT` | CIP-26 says at most 500 characters; stored as written, reported otherwise. |
| `decimals` | `BIGINT` | 0–19 in practice; a value outside [0, 255] (`TokenDecimals`) is stored and reported, no DB constraint. Stored as `BIGINT` to match the rest of the pipeline (Java `Long` in parser, entity, DTO) and avoid type-conversion noise at every boundary. The 4-byte overhead vs `INTEGER` is negligible. |
| `logo` | `TEXT` (PG/H2) / `LONGTEXT` (MySQL) | Base64-encoded image, up to ~87 KB per CIP-26. MySQL `TEXT` caps at 64 KB so `LONGTEXT` is required. PostgreSQL TOAST keeps the bulky column out of the row when not selected. |
| `updated`, `updated_by` | `TIMESTAMP`, `VARCHAR(255)` | Audit fields from the registry entry. |
| `properties` | `JSONB` (PG) / `JSON` (MySQL) / `TEXT` (H2) | Catch-all: full original `Mapping` JSON with per-property signed envelopes (`{value, signatures, sequenceNumber}`) and any non-well-known properties. |
| `validation_errors` | `JSONB` (PG) / `JSON` (MySQL) / `TEXT` (H2) | List of `{cip, field_name, field_category, code, error}` for what the entry breaks in CIP-26 (`sub_standard` is absent for CIP-26). `NULL` on rows written before `V0_1700_2` (never checked; the API leaves the field out and `valid` falls back to name and description present; a resync fills it); `[]` when the entry follows the CIP. |
| `last_synced_at` | `TIMESTAMP` | |

## `cip26_sync_state` — sync housekeeping

One row tracks the last commit synced from the CF GitHub registry.

| Column | Type | Note |
|---|---|---|
| `id` | `BIGSERIAL` (PG) / `BIGINT AUTO_INCREMENT` (H2, MySQL) PK | |
| `last_commit_hash` | `VARCHAR(40)` NOT NULL | Git SHA-1 = exactly 40 hex chars. |
| `last_synced_at` | `TIMESTAMP` | |

---

## `cip68_metadata` — on-chain reference NFT metadata (FT/NFT/RFT unified)

One row per *reference-NFT update*. Holds rows for all three CIP-68 label types
(222 NFT / 333 FT / 444 RFT) — different columns are populated depending on label.
`Cip68Processor` classifies each row at index time using cross-output detection
(observing the co-minted user-token prefix in the same transaction's outputs).

A datum whose transaction has the reference NFT's 222 NFT and no 333 or 444 token is **not stored** while the
reference NFT has no row (metric reason `nft_only`): it is an NFT's metadata, which is not served, and stored it
would answer for the 333 and 444 subjects of a token that was never minted. A 222 row is an update of a reference NFT
already stored, or a datum whose transaction also has a 333 or 444 token. See ADR 0002.

Primary key is `(policy_id, asset_name, slot, tx_hash)` — keying on `tx_hash` (like the rest of
yaci-store: stake_registration, governance, etc.) means the table preserves the full history of
reference-NFT updates, including multiple updates within the same slot (intra-block tx chaining),
without in-place overwrites. `ledger_tx_index` is a non-key ordering column: the latest row is resolved by
`ORDER BY slot DESC, ledger_tx_index DESC`. **`label` is per-row, not per-asset**: a single reference
NFT accumulates rows under multiple labels over its lifetime (an FT whose later
updates happened to be co-minted alongside a 222-prefixed NFT will have its newest
row stored under label=222). Read-path queries must **not** filter by label — see
`Cip68MetadataRepository.findFirstByPolicyIdAndAssetNameOrderBySlotDescLedgerTxIndexDesc`.

| Column | Type | Bound / Rationale |
|---|---|---|
| `policy_id` | `VARCHAR(56)` NOT NULL | 28 B Blake2b-224. Protocol-bounded. |
| `asset_name` | `VARCHAR(64)` NOT NULL | 0–32 B ledger max. |
| `slot` | `BIGINT` NOT NULL | |
| `tx_hash` | `VARCHAR(64)` NOT NULL | Cardano transaction hash. PK component — tx identity preserves per-update history. |
| `tx_index` | `INTEGER` NOT NULL | Producing tx's index within its block; a sub-transaction has its parent's. |
| `ledger_tx_index` | `INTEGER` NOT NULL | Producing tx's position in the order the ledger applies the block; a sub-transaction comes before its parent. Non-key ordering column — disambiguates same-slot updates. Added in `V0_1700_5`. |
| `label` | `INTEGER` NOT NULL | 222 / 333 / 444. See note above. |
| `name` | `TEXT` | CIP-68 datum field. Stored as written, however long. |
| `description` | `TEXT` | Can be arbitrarily long. |
| `ticker` | `TEXT` | Typically only label 333/444. |
| `url` | `TEXT` | CIP-68 datum field. |
| `decimals` | `BIGINT` | See `cip26_metadata.decimals` rationale. |
| `logo` | `TEXT` (PG/H2) / `LONGTEXT` (MySQL) | Base64-inline (mostly FTs). |
| `image` | `TEXT` | IPFS / `data:` / `https:` URL (mostly NFTs/RFTs). |
| `media_type` | `TEXT` | MIME type of the image. |
| `version` | `BIGINT` | CIP-68 schema version, typically 1. A version CIP-68 does not define (for example Greenland Reserve Coin's 0) is stored as it is, with an error; `NULL` when the datum holds an integer that does not fit a `BIGINT`. |
| `datum` | `TEXT` (PG/H2) / `LONGTEXT` (MySQL) NOT NULL | Full CBOR hex of the inline datum, kept for re-parse / audit. |
| `properties` | `JSONB` (PG) / `JSON` (MySQL) / `TEXT` (H2) | Catch-all: `files[]` (array of `{name, mediaType, src}`, kept as written even when an entry breaks the CIP) + collection-specific traits. A Plutus constructor is stored as `{"constructor": n, "fields": [...]}` and reported. A property is left out, and the rest of the datum is indexed, only when its value is nested deeper than 100 levels, which is an attack (Jackson cannot write a JSON document nested deeper than 1000). The full datum stays in `datum`. |
| `validation_errors` | `JSONB` (PG) / `JSON` (MySQL) / `TEXT` (H2) | List of `{cip, sub_standard, field_name, field_category, code, error}` for what the datum itself breaks in CIP-68, whatever the label (`sub_standard` is absent). What the label requires (`name`; `description` for 333; `image` for 444) is not stored: the API checks it when the token is served, for the label of the subject asked for, and reports it with that label as `sub_standard`, because the label is often guessed when a datum is indexed without its user token, and one reference NFT can serve a 333 and a 444 token. `NULL` on rows written before `V0_1700_2` (never checked; the API leaves the field out and `valid` falls back to name and description present; a resync fills it); `[]` when the datum follows the CIP. |
| `last_synced_at` | `TIMESTAMP` | |

Indexes: `idx_cip68_metadata_slot`, `idx_cip68_metadata_label`. See
`asset-ext-index.yml` for additional indexes that pay off at chain-tip scale.

---

## `invalid_token` (V0_1700_3)

What the module **drops** or cannot use, one row per item (ADR 0007). A token that is indexed keeps its problems in the
`validation_errors` of its own row and is not here. The table is written, not served: there is no API for it, read it with SQL.

| Column | Type | Meaning |
|---|---|---|
| `id` | `VARCHAR(64)` PK | SHA-256 of `standard, reason_code, policy_id, asset_name, tx_hash, output_index, origin`: the same item has the same id, so a replayed block or a re-run sync adds nothing |
| `standard` | `VARCHAR(16)` | the standard whose rule found the problem: `CIP-26`, `CIP-68`, `CIP-113` |
| `combined_with` | `VARCHAR(16)` NULL | the other standard of a combination (CIP-113 with CIP-26 or CIP-68) |
| `reason_code` | `VARCHAR(64)` | stable code: CIP-26 `filename_subject_mismatch`, `unusable_subject`, `unparseable_mapping`, `missing_git_history`, `logo_too_large` (the entry is stored without its logo); CIP-68 `datum_undecodable`, `datum_too_deep_to_decode`; CIP-113 `registry_node_unparseable`, `registry_node_spoofed`; all `processing_failure` (something nobody foresaw threw) |
| `reason` | `TEXT` | message for people, at most 500 characters |
| `policy_id`, `asset_name` | NULL | the token, when known (CIP-68: the reference NFT; CIP-113: the registry NFT, whose name is the registered policy) |
| `subject` | `VARCHAR(256)` NULL | the identifier as written |
| `slot`, `tx_hash`, `tx_index`, `output_index` | NULL | the on-chain origin (NULL for CIP-26) |
| `origin` | `VARCHAR(512)` NULL | the registry file name (CIP-26) |
| `details` | `JSONB` / `JSON` / `TEXT` NULL | bounded context (at most 2 KB), for example `{"inner_subject": "..."}` or `{"datum_prefix": "...", "exception": "..."}` |
| `first_seen_at` | `TIMESTAMP` | |

Indexes: `idx_invalid_token_slot`, `idx_invalid_token_reason (standard, reason_code)`, `idx_invalid_token_policy`. A rollback deletes the
rows with `slot >` the rollback slot; rows from the CIP-26 registry (no slot) are not touched. The CIP-26 rows of a file are replaced each
time the file is processed and removed when it is deleted from the registry.

```sql
SELECT standard, reason_code, count(*) FROM invalid_token GROUP BY 1, 2 ORDER BY 3 DESC;
```

---

## Dialect differences

| Concept | PostgreSQL | H2 | MySQL |
|---|---|---|---|
| Big text columns | `TEXT` | `TEXT` | `LONGTEXT` (`TEXT` caps at 64 KB) |
| JSON column | `JSONB` | `TEXT` | `JSON` |
| Auto-increment PK | `BIGSERIAL` | `BIGINT AUTO_INCREMENT` | `BIGINT AUTO_INCREMENT` |
| `TIMESTAMP` nullability | implicit nullable | implicit nullable | requires explicit `NULL` |

## Upgrading from an earlier release (including within 2.x)

`V0_1700_2` and `V0_1700_3` only add things: nullable `validation_errors` columns, the `invalid_token` table, text columns widened to
`TEXT`, and `cip68_metadata.version` made nullable. They rewrite no data, so a node upgrades in place and keeps serving. On PostgreSQL and
H2 the statements use `IF NOT EXISTS` and can be run again; on MySQL the column changes rewrite the two tables once (a few hundred thousand
rows on mainnet).

CIP-26 subjects are stored in lower case. No migration converts the upper-case subjects an earlier release stored (39 on
mainnet): 3.x is indexed from a full resync, CIP-26 included, so there are none. Do not run it on a database that keeps CIP-26 rows from an
earlier release: the next full sync would find their upper-case subjects stale and delete them. The 2.0.x line, which upgrades in place,
has a migration for it (`V0_1700_4`).

Rows written before the upgrade have `validation_errors = NULL`: never checked, which is not the same as "no errors". The API leaves
`validation_errors` out for them and `metadata.valid` falls back to the rule it had before (name and description both present). Only a
resync fills them in, and brings back the tokens that were dropped before; it is not needed for the node to work.

---

## `cip113_registry_node` (V0_1700_4) — CIP-113 programmable-token registry

One row per **version** of a registry node: the output that carries it (ADR 0011). A node is an output at the registry's script address
holding one NFT of the registry policy, whose token name is the node's key. It is re-created on every insert after it (its `next` changes) and
on every update of its scripts, and never removed, so a key has one row per version in its registry. Reads take only the configured
registries, and the current node of a key is its latest row there by `slot`, then `ledger_tx_index`, then `output_index` (two registries can each
hold a node of the key in one transaction). No row is updated in place. Filled by `Cip113Processor` from `AddressUtxoEvent`, not from the utxo store's tables, so it does not
depend on the utxo store's pruning, indexes or plugin filters. Mainnet has 9 node outputs so far (2026-11-24), a few kB.

An output is stored only if its datum is a registry node (7 fields, `Cip113RegistryNodeParser`), it is at the registry's script address (its
payment credential is the registry policy ID) and it holds the registry NFT of its own key. Anything else that holds a registry NFT is an
`invalid_token` row: `registry_node_unparseable` or `registry_node_spoofed`.

| Column | Type | Bound / Rationale |
|---|---|---|
| `key` | `VARCHAR(64)` NOT NULL | The datum's key: the registered policy ID (56 hex), or empty for the origin node, the head of the list. Up to 32 bytes, as the parser accepts. Reserved in H2 and MySQL: quoted there. |
| `registry_policy_id` | `VARCHAR(56)` NOT NULL | The policy of the registry NFT the node holds: which registry it belongs to. Reads take only the configured registries. |
| `slot` | `BIGINT` NOT NULL | |
| `tx_hash` | `VARCHAR(64)` NOT NULL | PK component: each version is its own row. |
| `tx_index` | `INTEGER` NOT NULL | The transaction's index in its block; a sub-transaction has its parent's. |
| `ledger_tx_index` | `INTEGER` NOT NULL | The transaction's position in the order the ledger applies the block; a sub-transaction comes before its parent. Orders two versions of a node in the same slot. Not part of the key. Added in `V0_1700_5`. |
| `output_index` | `INTEGER` NOT NULL | The output that carries the node. |
| `next` | `VARCHAR(64)` NOT NULL | The next key in the sorted list, or the `0xff` sentinel after the last node. Reserved in H2 and MySQL: quoted there. |
| `minting_logic_script`, `transfer_logic_script`, `third_party_transfer_logic_script`, `unfracking_logic_script` | `VARCHAR(56)` | The 28-byte hash of each credential, key or script (which one is not kept: the API does not serve it). `NULL` when absent; a `NULL` unfracking script means unfracking is forbidden. |
| `global_state_policy_id` | `VARCHAR(56)` | `global_state_cs` of the datum; `NULL` when empty. |
| `datum` | `TEXT` NOT NULL | The inline datum, CBOR hex, for re-parse and audit. At most 4,096 hex characters (the parser rejects longer ones). |
| `last_synced_at` | `TIMESTAMP` | |

Primary key `(key, registry_policy_id, slot, tx_hash)`: `key` first, as every read looks a key up. Index: `idx_cip113_registry_node_slot` (rollback deletes the rows with `slot >` the rollback slot).

