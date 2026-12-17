-- Review schema for ADR 0013. All objects live in the test database.
alter table delegation add column sub_tx_index integer check (sub_tx_index >= 0);
alter table transaction_child add column treasury_donation bigint;

create view review_latest_delegation as
select address, pool_id from (
    select address, pool_id, row_number() over (
        partition by address
        order by slot desc, tx_index desc,
                 case when sub_tx_index is null then 1 else 0 end desc,
                 sub_tx_index desc, cert_index desc
    ) as rn
    from delegation
) ranked where rn = 1;

create view review_donation_by_epoch as
select epoch, sum(donation) as total from (
    select epoch, treasury_donation as donation
    from transaction
    where invalid is not true and treasury_donation is not null
    union all
    select p.epoch, c.treasury_donation as donation
    from transaction_child c
    join transaction p on p.tx_hash = c.parent_tx_hash
    where p.invalid is not true and c.treasury_donation is not null
) applied group by epoch;
