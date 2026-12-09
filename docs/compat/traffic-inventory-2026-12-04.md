# Real-client traffic inventory, 2026-12-04 (M1.0)

> **Re-captured 2026-12-09 with Liquibase 4.24.0.** The first capture used Liquibase 5.0.4, which is under the Functional Source License; the project uses only permissively licensed software as evidence, so the raw file was replaced by a capture made with the Apache-2.0 4.24 line (Flyway, Hibernate and pgjdbc statements are unchanged: 654, 485 and 14; Liquibase 140 instead of 167, so 1,293 statements in total). The tables below were computed from the first capture and differ only in the Liquibase counts.

Captured with `TrafficCaptureTest` (`-Dlethe.capture=true`): the 17 real-client scenarios of `lethe-capture` (Hibernate 7.3.13, Flyway 13.13.0, Liquibase 4.24.0, pgjdbc 42.7.15) run against **Postgres 16.16 in Docker** with `log_statement=all`. Raw: `raw/traffic-capture-2026-12-09.tsv` (client, scenario, protocol, SQL). **1293 statements (the 2026-12-04 table below counted 1320, see the note)** (literals and parameters normalised). All 17 scenarios pass on the oracle. This is the input for M1.6 (client-driven catalog queries) and for the gap catalogue.

## Statements per client and kind

| Client | -- | /*no | DDL | DELETE | INSERT | SELECT | UPDATE | do | session | tx | Total |
|---|---|---|---|---|---|---|---|---|---|---|---|
| flyway | 2 | 32 | 75 | 0 | 14 | 225 | 0 | 1 | 165 | 140 | 654 |
| hibernate | 0 | 0 | 182 | 3 | 62 | 97 | 3 | 0 | 58 | 80 | 485 |
| liquibase | 0 | 0 | 9 | 2 | 8 | 42 | 4 | 0 | 40 | 62 | 167 |
| pgjdbc | 0 | 0 | 3 | 0 | 0 | 10 | 0 | 0 | 1 | 0 | 14 |

## Catalog relations the clients query (must exist in M1.6)

| Relation | Clients |
|---|---|
| `pg_class` | flyway, hibernate, liquibase, pgjdbc |
| `pg_namespace` | flyway, hibernate, liquibase, pgjdbc |
| `pg_catalog` | hibernate, liquibase, pgjdbc |
| `pg_description` | hibernate, liquibase, pgjdbc |
| `pg_settings` | hibernate, liquibase, pgjdbc |
| `pg_toast` | hibernate, liquibase, pgjdbc |
| `pg_type` | flyway, hibernate, pgjdbc |
| `pg_attrdef` | hibernate, pgjdbc |
| `pg_attribute` | hibernate, pgjdbc |
| `pg_get_expr` | hibernate, pgjdbc |
| `pg_get_keywords` | hibernate, liquibase |
| `pg_temp_` | liquibase, pgjdbc |
| `pg_toast_temp_` | liquibase, pgjdbc |
| `information_schema._pg_expandarray` | pgjdbc |
| `information_schema.sequences` | hibernate |
| `information_schema.tables` | flyway |
| `pg_am` | pgjdbc |
| `pg_constraint` | pgjdbc |
| `pg_database` | liquibase |
| `pg_depend` | flyway |
| `pg_get_indexdef` | pgjdbc |
| `pg_get_partkeydef` | liquibase |
| `pg_index` | pgjdbc |
| `pg_partitioned_table` | liquibase |
| `pg_proc` | flyway |
| `pg_roles` | flyway |
| `pg_try_advisory_xact_lock` | flyway |
| `pg_type_is_visible` | pgjdbc |

## Most frequent distinct statements that touch the catalog or the session (top 25)

- x110 [flyway] `SET ROLE '?'`
- x54 [flyway] `SHOW search_path`
- x53 [flyway] `SELECT EXISTS ( SELECT N FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = ? AND c.relname = ? AND c.relkind = '?' )`
- x31 [flyway] `SELECT COUNT(*) FROM pg_namespace WHERE nspname=?`
- x22 [flyway] `SELECT pg_try_advisory_xact_lock(N)`
- x21 [hibernate] `SET application_name = '?'`
- x20 [hibernate] `select current_schema()`
- x20 [hibernate] `select current_catalog`
- x20 [hibernate] `SHOW TRANSACTION ISOLATION LEVEL`
- x20 [flyway] `SELECT version()`
- x19 [liquibase] `SHOW SEARCH_PATH`
- x19 [liquibase] `SET LOCAL SEARCH_PATH TO public, "$user","public"`
- x18 [flyway] `SELECT CURRENT_USER`
- x18 [flyway] `SELECT rolname FROM pg_roles WHERE rolname ILIKE '?'`
- x18 [flyway] `SELECT current_schema`
- x17 [hibernate] `set client_min_messages = WARNING`
- x14 [flyway] `SELECT current_user`
- x10 [hibernate] `select string_agg(word, '?') from pg_catalog.pg_get_keywords() where word <> ALL ('?'::text[])`
- x10 [hibernate] `select version()`
- x10 [hibernate] `SELECT setting FROM pg_catalog.pg_settings WHERE name='?'`
- x9 [flyway] `select current_catalog`
- x6 [flyway] `SELECT EXISTS ( SELECT c.oid FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace LEFT JOIN pg_catalog.pg_depend d ON d.objid = c.oid AND d.deptype = '?' WHERE n.nspname = ? AND d.objid IS NULL AND c`
- x6 [liquibase] `SELECT current_database() AS "TABLE_CAT", n.nspname AS "TABLE_SCHEM", c.relname AS "TABLE_NAME", CASE n.nspname OPERATOR(pg_catalog.~) '?' OR n.nspname = '?' WHEN true THEN CASE WHEN n.nspname = '?' OR n.nspname = '?' THEN CASE c.`
- x4 [liquibase] `select version()`
- x2 [hibernate] `select * from information_schema.sequences`

## Functions called anywhere in the captured SQL (names only; includes DDL type names like `varchar`)

`_pg_expandarray`, `account`, `acct`, `all`, `audit`, `batch_job_execution`, `batch_job_execution_context`, `batch_job_execution_params`, `batch_job_instance`, `batch_step_execution`, `batch_step_execution_context`, `char`, `count`, `current_database`, `current_schema`, `current_schemas`, `databasechangelog`, `databasechangeloglock`, `doc`, `generate_series`, `item`, `lower`, `max`, `meta_child`, `meta_parent`, `min`, `nextval`, `now`, `nullif`, `numeric`, `operator`, `over`, `owner`, `pet`, `pg_get_expr`, `pg_get_indexdef`, `pg_get_keywords`, `pg_get_partkeydef`, `pg_try_advisory_xact_lock`, `pg_type_is_visible`, `pos`, `qrtz_blob_triggers`, `qrtz_calendars`, `qrtz_cron_triggers`, `qrtz_fired_triggers`, `qrtz_job_details`, `qrtz_locks`, `qrtz_paused_trigger_grps`, `qrtz_scheduler_state`, `qrtz_simple_triggers`, `qrtz_simprop_triggers`, `qrtz_triggers`, `replace`, `row_number`, `set_config`, `spring_session`, `spring_session_attributes`, `stamp`, `string_agg`, `t1`, `t2`, `tagged`, `timestamp`, `trim`, `varchar`, `version`

## Reading (M1.0)
- **The client-facing catalog surface is small and concrete:** 15 `pg_catalog` relations, 2 `information_schema` relations and 6 catalog functions (plus the `_pg_expandarray` helper), not the whole catalog. Names such as `pg_catalog`, `pg_toast`, `pg_temp_` in the list above are schema names inside patterns, not relations.
- **Flyway uses the transaction-scoped advisory lock** (`pg_try_advisory_xact_lock`), not the session-level one; the M1 plan was corrected accordingly.
- Session statements the clients send and the engine must accept: `SET ROLE`, `SET LOCAL search_path`, `SHOW search_path`, `SHOW TRANSACTION ISOLATION LEVEL`, `SET application_name`, `SET client_min_messages`, `select current_schema()`, `select current_catalog`, `SELECT current_user`, `SELECT version()`.
- Syntax the catalog queries need beyond plain SQL: `OPERATOR(pg_catalog.~)`, `ILIKE`, `<> ALL (array-literal)`, `string_agg`, `CASE`/`EXISTS` subqueries, qualified `pg_catalog.` names.
- Caveat: 17 scenarios, 5 client versions; other clients (Spring Boot's own initialisers, HikariCP validation, jOOQ, MyBatis) will add statements; the shadow proxy (M1.6) is how new ones are found.
