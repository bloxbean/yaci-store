-- db-sync writes epoch_param from the first Shelley epoch on. yaci-store also keeps a row for every Byron epoch, with
-- empty params ('{}'), so the V1 view listed those epochs with a null nonce and max_tx_size where db-sync has no row
-- (preprod epochs 0-3, mainnet 0-207). Every Shelley-or-later row of yaci carries protocol_major_ver; a Byron row never
-- does.
CREATE OR REPLACE VIEW ${schema}.epoch_param AS
SELECT ep.epoch                                   AS epoch_no,
       (ep.params ->> 'max_tx_size')::integer     AS max_tx_size,
       n.nonce                                    AS nonce
FROM ${yaci}.epoch_param ep
LEFT JOIN ${schema}.epoch_nonce n ON n.epoch = ep.epoch
WHERE ep.params ->> 'protocol_major_ver' IS NOT NULL;
