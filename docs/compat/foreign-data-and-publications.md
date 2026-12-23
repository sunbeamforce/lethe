# Foreign data, replica identity and publications

What Lethe does for these features, and what it refuses. Every behaviour listed was compared with real PostgreSQL 16 to 19
servers by the corpora named below (0 divergences), and the psql meta commands by `tools/psql-compare` (98 commands
identical on 16, 17 and 18).

## Foreign data

* Wrappers, servers and user mappings: `CREATE`, `ALTER`, `DROP`, `OWNER TO`, `RENAME TO`, `COMMENT ON`, `GRANT`/`REVOKE USAGE`,
  `DROP ... CASCADE` reports, `DROP OWNED`, `REASSIGN OWNED`, rollback and template clones.
* Foreign tables: `CREATE`, `ALTER`, `DROP FOREIGN TABLE`, table and column options, `COMMENT ON FOREIGN TABLE`, the
  server's refusals (primary key, unique, foreign key and exclusion constraints, `LIKE` before PostgreSQL 18, `MERGE`,
  `COPY`, `CREATE INDEX`, row level security, `CLUSTER`, `REINDEX`).
* **No handler.** No function can return `fdw_handler` in Lethe, so a wrapper never has a handler. Reading or writing a
  foreign table fails as it does on the server for a wrapper without a handler:
  `foreign-data wrapper "w" has no handler` (55000). `HANDLER` and `VALIDATOR` with an existing function are refused by name.
* Catalogs and views: `pg_foreign_data_wrapper`, `pg_foreign_server`, `pg_user_mapping`, `pg_user_mappings`,
  `pg_foreign_table`, `information_schema.foreign_data_wrappers`, `foreign_servers`, `user_mappings`, `foreign_tables`,
  their option views and `column_options`; psql `\dew`, `\des`, `\deu`, `\det`, `\dE` and the foreign table part of `\d`.
* Not done: `IMPORT FOREIGN SCHEMA`, `postgres_fdw`/`file_fdw`, `CREATE FOREIGN TABLE ... PARTITION OF` and `INHERITS`.

Corpora: `fdw-ddl`, `fdw-roles`, `fdw-privilege-functions`, `fdw-information-schema`, `fdw-tables`, `fdw-tables-use`,
`fdw-tables-visibility`.

## Replica identity

`ALTER TABLE|MATERIALIZED VIEW ... REPLICA IDENTITY DEFAULT | FULL | NOTHING | USING INDEX`, with the server's index rules
(unique, immediate, not partial, not an expression, columns not null), `pg_class.relreplident`, `pg_index.indisreplident`,
and the refusals for views, sequences and foreign tables. Dropping NOT NULL on a replica index column is refused.

Known limit: an index dropped while it is the replica identity and recreated under the same name is not tracked.

Corpora: `replica-identity`, `replica-identity-index`, `replica-identity-kinds`.

## Publications

* `CREATE`, `ALTER` and `DROP PUBLICATION` for tables (`ONLY`, `*`, inheritance children, partitioned tables), `FOR TABLES IN
  SCHEMA`, `FOR ALL TABLES`, the options `publish`, `publish_via_partition_root` and (PostgreSQL 18 and later)
  `publish_generated_columns`; `ADD`, `DROP` and `SET` of objects, `RENAME`, `OWNER TO`, `COMMENT`; the server's privilege
  rules and refusals; the `"wal_level" is insufficient to publish logical changes` warning.
* Row filters (`WHERE`) and column lists: validated as the server does, shown as `pg_get_expr` shows them, kept up to date by
  `RENAME COLUMN`, protected by `DROP COLUMN` (and `CASCADE`) and `ALTER COLUMN TYPE`.
* Catalogs and views: `pg_publication`, `pg_publication_rel`, `pg_publication_namespace`, `pg_publication_tables`,
  `pg_relation_is_publishable`; psql `\dRp`, `\dRp+` and the `Publications:` footer of `\d`.
* **Replica identity rule.** `UPDATE`, `DELETE`, `MERGE` and `INSERT ... ON CONFLICT DO UPDATE` on a published table need a
  replica identity (a primary key, `FULL` or an index), and a row filter or column list must fit it; the errors are the
  server's (55000 and 42P10 with their hints and details).
* Lethe does no logical decoding: a publication is catalog state and the rules above, nothing is sent anywhere.

Row filters check functions, operators and casts by the types of their arguments against the server's own `pg_proc`,
`pg_operator` and `pg_cast` (so `to_char(timestamptz, ...)`, `timestamptz + interval` and `id::text` are refused and
`extract(year from d)` is accepted, as on the server). Known limit: when an argument's type cannot be told, the least stable
function of that name counts; virtual generated columns (PostgreSQL 18) are not modelled.

Corpora: `publication-ddl`, `publication-membership`, `publication-roles`, `publication-filters`, `publication-columns`,
`publication-identity`, `publication-dependencies`, `publication-generated`, `publication-filter-volatility`.
