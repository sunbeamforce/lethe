# Gate G6: the system catalogs (plan M10 W4)

Measured on 2026-12-15 on the local `release/0.2` branch. The catalogs are a registry generated from real PostgreSQL 16, 17, 18 and 19 servers
([ADR 0027](../adr/0027-catalogs-are-a-registry-generated-from-the-oracle.md)); this page records what they now match and what is left.

## Numbers

| Measure | Result |
|---|---|
| `pg_catalog` relations with the server's exact columns | 81 of 140 (51 before the relation work of W4e, 37 before W4b step 3); none with different columns |
| `information_schema` relations with the server's exact columns | 43 of 69 (23 before); none with different columns |
| Relations that common tools read (44 selected) | 43 match, 1 missing (`pg_stat_user_tables`) |
| Built-in rows | `pg_proc`, `pg_type`, `pg_operator`, `pg_cast`, `pg_aggregate`, `pg_language`, `pg_am`, `pg_collation`, `pg_description`, `pg_class`, `pg_attribute`, `pg_index`, `pg_constraint` and 30 more relations, compared column by column with the oracle on 16 to 19 (corpus `catalog-registry`) |
| Extension rows | 11 extensions (`btree_gin`, `btree_gist`, `citext`, `hstore`, `ltree`, `pg_stat_statements`, `pg_trgm`, `pgcrypto`, `tablefunc`, `unaccent`, `uuid-ossp`); `pg_depend` membership counts equal the server's |
| psql meta commands (`tools/psql-compare/run.py`, 67 commands: `\l \dn \dt+ \d \d+ \di+ \dv \dm \ds \dT \dD \df+ \do \dx \dx+ \dd \dp \ddp \du \dC \dS \sf \sv`, ...) | identical output to the server on PostgreSQL 16, 17 and 18 (0 of 67 differ); 19 not run (no server image) |
| JDBC `DatabaseMetaData` comparison | unchanged, passes |
| Differential suites | green on all four profiles, 57 tests each, 0 divergences |
| Engine jar | 2.49 MB in total (budget: at most 3 MB added) |
| First use of a catalog | a first `select count(*) from pg_proc` through psql takes 0.23 s against 0.37 s for the first `select 1`; the budget is +0.5 s |

## What was done

* Built-in catalog rows as Kotlin source with the majors each row exists in; user objects merge in with oids from 16384.
* `int2vector`, `oidvector`, `regproc` family from the registry; `pg_get_functiondef`, `pg_get_triggerdef`, `pg_describe_object`, `pg_partition_ancestors`,
  `pg_available_extensions()`, the `*_is_visible` functions, `obj_description` for every kind of object.
* Types and constraint text as the server writes them (`amount >= 0::numeric`, schema-qualified user types).
* `\dx+` and `pg_depend` for extensions: `CREATE EXTENSION` places the extension's real catalog rows at reserved oids.
* A PostgreSQL function Lethe does not implement, called with arguments the server accepts, fails with SQLSTATE `0A000` and says so (it was `42883`, the same as a typo);
  a call the server would also refuse is still `42883`.
* Object identifiers made for array, domain and composite types were forgotten between statements; fixed.

## Open items

* `pg_catalog`: 59 relations missing, mostly `pg_stat_*`, `pg_statio_*`, replication and server-file views (they report server state Lethe does not have); `pg_shdepend`, `pg_rules`, `pg_publication_tables`.
* `information_schema`: 26 relations missing that need the rows to be computed from user objects (`view_column_usage`, `routine_table_usage`, `collations`, ...). They are left missing
  rather than empty, because an empty answer would be a silent difference.
* Table row types (`pg_type` rows named like each table) are not listed; `pg_depend` has the extension membership only, not the dependencies of user objects.
* `regproc` still accepts any name while an extension is installed that the registry does not describe (none of the 11 supported ones).
* The browsing checklist below has not been run (it needs the tools on a machine of the maintainers).
* `pg_dump -s` (stretch, not a gate) has not been tried.

## Browsing checklist (run once by hand; the tools are not available to CI)

Start `lethe-server` on a loopback port, create a schema with a table with an identity column, a foreign key, a partial index, a view, an enum and a function, install `citext`,
then, in each tool, check that the item opens without an error and shows what `psql \d` shows:

| Tool | Check |
|---|---|
| pgAdmin 4 | server tree: schemas, tables, columns, constraints, indexes, views, functions, types, extensions; the SQL tab of a table and of a function; the properties dialogs of a table and a sequence |
| DBeaver | database navigator with the same objects; the DDL tab of a table; the ER diagram of the schema; the data editor on a table with a foreign key |
| IntelliJ database tool | introspection of the schema, the table DDL, a query console with completion of table and column names |

Record the tool version and each failing item (with the query the tool sent, taken from `log_statement`) in this file.
