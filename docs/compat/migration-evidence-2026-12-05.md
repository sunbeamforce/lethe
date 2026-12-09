# Migration evidence sweep (M2.4b), 2026-12-05

Public Flyway-style migration histories of open-source projects, run in version order, one history per migration directory, statement by statement, on real PostgreSQL 16.16 and on Lethe. Only counts and construct labels are kept here: no script text, no copied code; the downloaded files lived in a scratch directory outside this repository. The harness is `lethe-bench/src/test/kotlin/com/sunbeamforce/lethe/bench/MigrationEvidenceTest.kt` (run with `-Dlethe.evidence.dir=<dir>`).

## Sources (shallow read-only clones at these commits; each project keeps its own licence)

| project | commit | licence file starts with | migration files used |
|---|---|---|---|
| apache/dolphinscheduler | 91d38864c4 | Apache License Version 2.0, January 2004 http://www.apache.o | 31 |
| apache/ranger | 260f7e1dc2 | Apache License Version 2.0, January 2004 http://www.apache.o | 16 |
| camunda/camunda-bpm-platform | ee4826e5e7 | Apache License Version 2.0, January 2004 http://www.apache.o | 80 |
| conductor-oss/conductor | 9e59182a86 | Apache License Version 2.0, January 2004 http://www.apache.o | 53 |
| dhis2/dhis2-core | 9d27ab2269 | BSD 3-Clause License Copyright (c) 2004-2025, University of  | 360 |
| eclipse-hawkbit/hawkbit | 8345ce1e8d | Eclipse Public License - v 2.0 THE ACCOMPANYING PROGRAM IS P | 8 |
| hmcts/ccd-data-store-api | 6444816cee | The MIT License (MIT) Copyright (c) 2017 HMCTS (HM Courts &  | 17 |
| hmcts/ccd-definition-store-api | 2461e54c72 | The MIT License (MIT) Copyright (c) 2017 HMCTS (HM Courts &  | 91 |
| kestra-io/kestra | 61fba4983b | Apache License Version 2.0, January 2004 https://www.apache. | 57 |
| ministryofjustice/hmpps-activities-management-api | 0c24f7ee51 | MIT License Copyright (c) 2020-2021 Crown Copyright (Ministr | 195 |
| navikt/familie-ba-sak | ab71525de2 | MIT License Copyright (c) 2019 NAV Permission is hereby gran | 301 |
| navikt/familie-ef-sak | db8e08cd19 | MIT License Copyright (c) 2019 NAV Permission is hereby gran | 146 |
| navikt/familie-ks-sak | ed83c5c276 | MIT License Copyright (c) 2023 NAV Permission is hereby gran | 52 |
| spring-cloud/spring-cloud-dataflow | a1216d3594 | Apache License Version 2.0, January 2004 https://www.apache. | 27 |
| thingsboard/thingsboard | b5386a566c | License text copyright (c) 2020 MariaDB Corporation Ab, All  | 16 |
| zalando/nakadi | 09f70f8614 | The MIT License (MIT) Copyright (c) 2015 Zalando SE Permissi | 16 |

Selection: well-known Spring/JVM projects with Postgres migrations; only `.sql` files in migration or upgrade directories; other-dialect directories skipped by name; histories that Postgres itself mostly rejects (another dialect, or depending on a baseline not in the folder) are listed in the harness output but do not count in the rankings. dhis2-core was capped at 360 files, no project at more than 500. Liquibase XML projects were not included (their SQL is generated at run time; the Liquibase client scenarios already pass).

## Headline

Histories: 30 Postgres-dialect histories in 15 projects (43 other-dialect histories skipped); statements 8429; both accept 5686; Lethe gaps 749 (+ 938 cascades); both reject 1056; Lethe more lenient 0.

Reading: about two thirds of all statements run identically on both servers. A *cascade* is an error that follows an earlier Lethe gap in the same history and only says a relation, column or type is missing; the real gaps are the first number.

## Per project (Postgres-dialect histories only)

| project | both ok | gaps | cascades | both reject |
|---|---|---|---|---|
| apache/dolphinscheduler | 623 | 35 | 0 | 286 |
| apache/ranger | 158 | 17 | 6 | 73 |
| camunda/camunda-bpm-platform | 947 | 0 | 0 | 281 |
| conductor-oss/conductor | 159 | 14 | 0 | 0 |
| dhis2/dhis2-core | 2515 | 59 | 16 | 175 |
| eclipse-hawkbit/hawkbit | 122 | 0 | 0 | 12 |
| hmcts/ccd-data-store-api | 48 | 22 | 157 | 1 |
| hmcts/ccd-definition-store-api | 174 | 160 | 278 | 0 |
| kestra-io/kestra | 38 | 56 | 58 | 51 |
| ministryofjustice/hmpps-activities-management-api | 593 | 106 | 45 | 1 |
| navikt/familie-ef-sak | 19 | 113 | 213 | 76 |
| navikt/familie-ks-sak | 75 | 58 | 155 | 0 |
| spring-cloud/spring-cloud-dataflow | 117 | 12 | 10 | 1 |
| thingsboard/thingsboard | 98 | 85 | 0 | 98 |
| zalando/nakadi | 0 | 12 | 0 | 1 |

## Gaps ranked by the number of projects they hit


| gap | projects | statements |
|---|---|---|
| CreateFunctionStmt | 6 | 65 |
| DoStmt | 5 | 48 |
| ViewStmt | 4 | 97 |
| ALTER SEQUENCE option owned_by | 4 | 50 |
| DROP OBJECT_VIEW | 4 | 47 |
| 42804 expression is of type regclass but should be text | 4 | 36 |
| XX000 internal error: NullPointerException: null at com.sunbeamforce.lethe.sql.AstBuilder | 4 | 25 |
| index key ordering | 4 | 5 |
| index method gin | 3 | 18 |
| function to_timestamp() | 3 | 7 |
| CreateTrigStmt | 3 | 6 |
| RENAME of OBJECT_TABCONSTRAINT | 3 | 6 |
| function localtimestamp() | 2 | 66 |
| CommentStmt | 2 | 22 |
| CreateEnumStmt | 2 | 8 |
| ALTER SEQUENCE option increment | 2 | 7 |
| WITH (common table expressions) | 2 | 4 |
| VacuumStmt | 2 | 2 |
| function to_date() | 1 | 78 |
| 23502 null value in column "_" of relation "_" violates not-null constraint | 1 | 69 |
| partitioned, inherited or typed tables | 1 | 16 |
| operator ->> | 1 | 10 |
| type tsvector | 1 | 6 |
| type public.security_classification | 1 | 5 |
| dropping a column that is part of a key, foreign key or index | 1 | 5 |
| AlterDefaultPrivilegesStmt | 1 | 5 |
| CreateRoleStmt | 1 | 3 |
| type public.securityclassification | 1 | 2 |
| type public.displaycontext | 1 | 2 |
| type log_level | 1 | 2 |
| type modifier | 1 | 1 |
| function removekeys() | 1 | 1 |
| function remove_x_policy_zone_id() | 1 | 1 |
| ALTER TABLE AT_SetStorage | 1 | 1 |
| DROP OBJECT_TRIGGER | 1 | 1 |
| function alter_uid_not_null_all_tables_missing() | 1 | 1 |
| function create_missing_uid_indexes_all_tables() | 1 | 1 |
| type public.significant_item_type | 1 | 1 |
| type public.case_users_audit_action | 1 | 1 |
| type public.definitionstatus | 1 | 1 |
| type public.webhook_type | 1 | 1 |
| ALTER TABLE AT_SetStatistics | 1 | 1 |
| type state_type | 1 | 1 |
| operator #>> | 1 | 1 |
| operator -> | 1 | 1 |
| 2BP01 cannot drop table appointment_tier because other objects depend on it | 1 | 1 |
| 2BP01 cannot drop table appointment_host because other objects depend on it | 1 | 1 |
| function current_date() | 1 | 1 |
| 42883 operator does not exist: date - timestamp with time zone | 1 | 1 |
| DROP COLUMN ... CASCADE | 1 | 1 |
| table constraint CONSTR_EXCLUSION | 1 | 1 |
| CreateExtensionStmt | 1 | 1 |
| ALTER TABLE AT_SetIdentity | 1 | 1 |
| GrantRoleStmt | 1 | 1 |
| CreateSchemaStmt | 1 | 1 |
| GrantStmt | 1 | 1 |
| 22023 role "_" does not exist | 1 | 1 |


## Statement kinds and how many Lethe failed


| kind | statements | Lethe gaps and cascades |
|---|---|---|
| AlterTableStmt | 3096 | 337 |
| IndexStmt | 1670 | 383 |
| CreateStmt | 1197 | 162 |
| InsertStmt | 728 | 282 |
| DropStmt | 538 | 83 |
| (syntax error) | 234 | 0 |
| UpdateStmt | 222 | 70 |
| CreateSeqStmt | 193 | 0 |
| ViewStmt | 97 | 97 |
| RenameStmt | 93 | 29 |
| CreateFunctionStmt | 73 | 65 |
| AlterSeqStmt | 63 | 57 |
| DoStmt | 49 | 48 |
| DeleteStmt | 47 | 17 |
| SelectStmt | 41 | 4 |
| TransactionStmt | 29 | 0 |
| CommentStmt | 22 | 22 |
| CreateEnumStmt | 8 | 8 |
| CreateTrigStmt | 7 | 6 |
| AlterDefaultPrivilegesStmt | 5 | 5 |
| VariableSetStmt | 5 | 3 |
| CreateRoleStmt | 3 | 3 |
| VacuumStmt | 2 | 2 |
| GrantRoleStmt | 2 | 1 |
| CreateExtensionStmt | 2 | 1 |
| AlterEnumStmt | 1 | 0 |
| CreateSchemaStmt | 1 | 1 |
| GrantStmt | 1 | 1 |


## Constructs seen


| construct | statements | projects |
|---|---|---|
| index method btree | 1651 | 14 |
| alter table AT_AddColumn | 519 | 13 |
| alter table AT_AddConstraint | 2310 | 11 |
| alter table AT_AlterColumnType | 41 | 9 |
| alter table AT_DropColumn | 77 | 8 |
| alter table AT_DropConstraint | 56 | 8 |
| expression index | 146 | 7 |
| alter table AT_ColumnDefault | 80 | 7 |
| function language plpgsql | 52 | 6 |
| partial index | 32 | 5 |
| view | 97 | 4 |
| index concurrently | 70 | 4 |
| alter table AT_SetNotNull | 37 | 4 |
| alter table AT_DropNotNull | 15 | 4 |
| function language sql | 21 | 3 |
| index method gin | 19 | 3 |
| trigger | 7 | 3 |
| comment on OBJECT_COLUMN | 18 | 1 |
| partitioned table | 16 | 1 |
| comment on OBJECT_TABLE | 2 | 1 |
| extension uuid-ossp | 1 | 1 |
| alter table AT_SetStorage | 1 | 1 |
| alter table AT_SetIdentity | 1 | 1 |
| grant OBJECT_SCHEMA | 1 | 1 |
| alter table AT_SetStatistics | 1 | 1 |
| comment on OBJECT_TABCONSTRAINT | 1 | 1 |
| comment on OBJECT_FUNCTION | 1 | 1 |
| extension timescaledb | 1 | 1 |


## What both servers rejected (not Lethe's gaps)


| error | statements |
|---|---|
| 42P01 relation "_" does not exist | 777 |
| 42601 syntax error at or near "_" | 230 |
| 42704 type "_" does not exist | 11 |
| 42704 index "_" does not exist | 9 |
| 42P07 relation "_" already exists | 7 |
| 42703 column "_" does not exist | 7 |
| 42883 function parse_iso8601_datetime(text) does not exist | 4 |
| 42601 Unterminated block comment started at position 0 in SQL /* | 4 |
| 42P01 table "_" does not exist | 1 |
| 42704 role "_" does not exist | 1 |
| 42703 column b.arsak does not exist | 1 |
| 42703 column "_" of relation "_" does not exist | 1 |
| 42703 column soknad_grunnlag.soknadsskjema_id does not exist | 1 |
| 0A000 extension "_" is not available | 1 |
| 42883 function update_updated_datetime() does not exist | 1 |


## Conclusions for M2.5 and M2.5b (what the evidence reorders)

1. **Defects first (cheap, blocked adopters in 4+ projects):** `DROP FUNCTION` / `DROP TYPE` crash the AST builder with a NullPointerException instead of failing cleanly; `nextval('seq'::regclass)` as a column default (the form every dumped schema uses) is rejected because `nextval` takes only text; `ALTER SEQUENCE ... OWNED BY` and the sequence options other than restart; `ASC/DESC/NULLS` in index keys; index methods other than btree (`gin`, `gist`, `brin`, `hash`) on plain indexes; `VACUUM`/`ANALYZE`; `RENAME CONSTRAINT`; `COMMENT ON`; `localtimestamp`, `to_date`, `to_timestamp`.
2. **Object breadth confirmed and ordered by evidence:** views and `DROP VIEW` (4 projects, 97 statements), PL/pgSQL functions and `DO` blocks (6 and 5 projects), enums (2), triggers (3), partitioned tables (1), then `CREATE EXTENSION` (`uuid-ossp` once, `timescaledb` once) and roles/grants (rare in application migrations: one project each).
3. **jsonb and text search** are rarer than the plan assumed in these histories (`->>` in one project, `tsvector` in one): M2.6 can follow M2.7.
4. Almost all remaining failures are *cascades* of the first gap in a history, so fixing the first-gap list moves the pass rate a lot more than the raw gap count suggests.

## After the first round of fixes (same histories, same day)

The defects in conclusion 1 were fixed (see `dump-style-schema.sql`, 96 statements identical to Postgres 16): both-accept rose from 5,686 to **6,317** of 8,429 statements (67% to 75%), real gaps fell from 749 to **468**, cascades from 938 to 588. What is left, ranked by projects hit: PL/pgSQL functions (6 projects, 65 statements) and `DO` blocks (5, 48), views and `DROP VIEW` (4, 97 + 47), `DROP FUNCTION` (3), `to_timestamp` (3) and `to_date` (1, 78 statements), triggers (3), the jsonb operators `->>`/`->` (2), enums (2), common table expressions (2), partitioned tables (1, 16), `tsvector` (1), roles and default privileges (1).

## Order decided from this (recorded in the M2 plan)

1. Small and frequent first: views (with `DROP VIEW`), enums (`CREATE TYPE ... AS ENUM`, `ALTER TYPE ADD VALUE`), `to_date`/`to_timestamp`/`to_char` format patterns, `WITH` (M2.5).
2. Then the rest of M2.5 (DISTINCT ON, LATERAL, regexp and string functions, window frames, aggregate options).
3. Then PL/pgSQL, `DO` and triggers (M2.7), which the evidence ranks as the single biggest remaining gap; jsonb (M2.6) after it.


## After views, enums, WITH, the function library, window functions, date formats and PL/pgSQL (same histories, later the same day)

Both-accept rose to **6,967 of 8,433 statements (82.6%)**; real gaps fell from 468 to **258** (149 cascades); three statements only Lethe accepts. Ranked by projects hit, what is left: jsonb operators `#>>` (3 projects, 128 statements), `->>` and `->` (M2.6); `CREATE TRIGGER` (3 projects, 6 statements: needs trigger functions); `refcursor` (2); `WITH` in front of `INSERT`/`UPDATE`/`DELETE` (2, 4 statements); partitioned tables (1, 16); `BEGIN ATOMIC` function bodies (1, 13); `ARRAY(subquery)` (1, 11); `tsvector` and text search (1); `date - timestamptz` (1); `CASE` result type resolution text/bigint (1); template error for a `to_date` pattern (1); `GROUP BY` of a primary key with functionally dependent columns (1); roles and default privileges (1).
