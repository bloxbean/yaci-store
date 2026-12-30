-- Minimal copies of the yaci-store tables the dbsync-compat views read, with their indexes, taken from yaci's own
-- postgresql migrations (db/store/postgresql). Run on a connection whose current schema is yaci's schema. The indexes
-- of yaci's create-index.sql are not here (an install can lack them); tests that need them create them.
create table block
(
    hash               varchar(64) not null primary key,
    number             bigint,
    body_hash          varchar(64),
    body_size          integer,
    epoch              integer,
    total_output       numeric(38)  null,
    total_fees         bigint       null,
    block_time         bigint       null,
    era                smallint,
    issuer_vkey        varchar(64),
    leader_vrf         jsonb,
    nonce_vrf          jsonb,
    prev_hash          varchar(64),
    protocol_version   varchar(64),
    slot               bigint,
    vrf_result         jsonb,
    vrf_vkey           varchar(64),
    no_of_txs          integer,
    slot_leader        varchar(56),
    epoch_slot         integer,
    op_cert_hot_vkey   varchar(64) null,
    op_cert_seq_number bigint null,
    op_cert_kes_period bigint null,
    op_cert_sigma      varchar(256) null,
    create_datetime    timestamp,
    update_datetime    timestamp
);
create index idx_block_number on block(number);
create index idx_block_epoch on block(epoch);
create index idx_block_slot on block(slot);

create table transaction
(
    tx_hash                 varchar(64) not null primary key,
    auxiliary_datahash      varchar(64),
    block_hash              varchar(64),
    collateral_inputs       jsonb,
    collateral_return       jsonb,
    fee                     bigint,
    inputs                  jsonb,
    invalid                 boolean,
    network_id              smallint,
    outputs                 jsonb,
    reference_inputs        jsonb,
    required_signers        jsonb,
    script_datahash         varchar(64),
    slot                    bigint,
    total_collateral        bigint,
    ttl                     bigint,
    validity_interval_start bigint,
    collateral_return_json  jsonb,
    tx_index                integer,
    treasury_donation       bigint,
    epoch                   integer,
    block                   bigint,
    block_time              bigint,
    update_datetime         timestamp
);
create index idx_transaction_slot on transaction(slot);

create table transaction_metadata
(
    id                    uuid not null primary key,
    slot                  bigint,
    tx_hash               varchar(64) not null,
    label                 varchar(255),
    body                  text,
    cbor                  text,
    block                 bigint,
    block_time            bigint,
    update_datetime       timestamp,
    tx_index              int
);
create index idx_txn_metadata_slot on transaction_metadata(slot);

create table address_utxo
(
    tx_hash               varchar(64) not null,
    output_index          smallint    not null,
    slot                  bigint,
    block_hash            varchar(64),
    epoch                 integer,
    lovelace_amount       bigint       null,
    amounts               jsonb,
    data_hash             varchar(64),
    inline_datum          text,
    owner_addr            varchar(500),
    owner_addr_full       text,
    owner_stake_addr      varchar(255),
    owner_payment_credential varchar(56),
    owner_stake_credential  varchar(56),
    script_ref            text,
    reference_script_hash varchar(56) null,
    is_collateral_return  boolean,
    block                 bigint,
    block_time            bigint,
    update_datetime       timestamp,
    tx_index              int,
    primary key (output_index, tx_hash)
);
create index idx_address_utxo_slot on address_utxo(slot);

create table tx_input
(
    output_index          smallint      not null,
    tx_hash                     varchar(64) not null,
    spent_at_slot               bigint,
    spent_at_block              bigint,
    spent_at_block_hash         varchar(64),
    spent_block_time            bigint,
    spent_epoch                 integer,
    spent_tx_hash               varchar(64) null,
    primary key (output_index, tx_hash)
);
create index idx_tx_input_slot on tx_input(spent_at_slot);
create index idx_tx_input_block on tx_input(spent_at_block);

create table assets
(
    id                    uuid not null primary key,
    slot                  bigint,
    tx_hash               varchar(64) not null,
    policy                varchar(56),
    asset_name            varchar(255),
    unit                  varchar(255),
    fingerprint           varchar(255),
    quantity              bigint,
    mint_type             varchar(4),
    block                 bigint,
    block_time            bigint,
    update_datetime       timestamp,
    tx_index              int
);
create index idx_assets_slot on assets(slot);

create table datum
(
    hash  varchar(64) not null primary key,
    datum text,
    created_at_tx varchar(64),
    create_datetime timestamp,
    update_datetime timestamp,
    slot  bigint
);
create index idx_datum_slot on datum(slot);

create table epoch_param
(
    epoch  integer not null,
    params jsonb,
    cost_model_hash varchar(64) null,
    slot   bigint,
    block              bigint,
    block_time         bigint,
    update_datetime    timestamp,
    primary key (epoch)
);

create table cursor_
(
    id          integer not null,
    block_hash  varchar(64),
    slot        bigint,
    block_number bigint,
    era         int,
    prev_block_hash varchar(64),
    create_datetime  timestamp,
    update_datetime  timestamp,
    primary key (id, block_hash)
);

create table store_state
(
    state_id        varchar(100) not null,
    status          varchar(50),
    slot            bigint,
    block           bigint,
    block_hash      varchar(64),
    data            text,
    update_datetime timestamp,
    primary key (state_id)
);
