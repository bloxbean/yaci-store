create table transaction_child (
    parent_tx_hash varchar(64) not null references transaction(tx_hash) on delete cascade,
    child_index integer not null check (child_index >= 0),
    child_tx_hash varchar(64) not null,
    primary key (parent_tx_hash, child_index)
);

create index idx_transaction_child_hash on transaction_child(child_tx_hash);
