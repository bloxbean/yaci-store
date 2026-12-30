-- Empty one-column table that holds db-sync index names. Clients look index names up in pg_indexes
-- and run CREATE INDEX when one is missing, which fails over views. The real indexes live under
-- cx_* names on the side tables and on yaci's tables; the configured names are created on this table.
CREATE TABLE IF NOT EXISTS ${schema}.index_name_holder (x integer);
