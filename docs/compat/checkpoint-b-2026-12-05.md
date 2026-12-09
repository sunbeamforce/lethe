# Review checkpoint B: SQL breadth, PL/pgSQL, jsonb, test integrations (M2.5-M2.8), measured 2026-12-05

One development machine, same JVM for Lethe and H2 where compared; indicative numbers. Checkpoint A (locks, M2.0-M2.4) is in `checkpoint-a-2026-12-05.md`.

## 1. Correctness against real PostgreSQL 16.16

| Corpus | Size | Result |
|---|---|---|
| Synthetic SQL cases | 51 cases | **50 match exactly**; the one left is `transaction-time-and-isolation` (2 of 8 statements: `SERIALIZABLE`, planned for M7) |
| Multi-session scripts | 179 scripts | 0 differ |
| Generated lock-pair matrix | 296 scripts | 0 differ |
| Public scripts (Spring, Quartz and similar schemas) | 8 | 0 differ |
| Metadata calls (pgjdbc `DatabaseMetaData`) | all | 0 differ |
| Shadow run (client traffic replayed on PostgreSQL) | 1,094 statements | 0 differ |
| Real-client scenarios (Hibernate, Flyway, Liquibase, pgjdbc) | **17 of 17** pass on Lethe (they were 16 of 17 at checkpoint A; H2 passes 12) | asserted by `LetheClientScenariosTest` |
| Spring Boot sample apps | 12 tests per Boot line | pass on Lethe for Boot 3.2.4 and Boot 4.2.0, and on PostgreSQL 16 (9 of 9 applicable) |

New corpora since checkpoint A (all identical to PostgreSQL): views, enums, `WITH`, aggregates with `FILTER`/`ORDER BY`, library functions, lateral and `unnest`, window frames, date formats, index and join paths, PL/pgSQL (78 + 94 statements), triggers (63), jsonb (74), SQL gap round (58), extensions/roles/materialized views/deferrable constraints/`to_char` (74 + 18).

## 2. Evidence from public migration scripts (M2.4b, repeated after each round)

| After | Statements both accept | Real gaps |
|---|---|---|
| Start of M2.5 | 6,262 of 8,433 | 468 |
| views, enums, WITH, functions, windows, dates, PL/pgSQL | 6,967 (82.6%) | 258 |
| triggers, jsonb, SQL gap round | **7,118 (84.4%)** | **114** |

What is left is mostly single-project: partitioned/inherited tables, `BEGIN ATOMIC` function bodies, text search, `refcursor`, `to_date` error texts. The sweep was re-run before M2.5b (extensions, roles, materialized views, deferrable constraints); those items address constructs seen in the earlier sweeps and are covered by their own corpora.

## 3. Performance (re-run of the checkpoint A measurements, 100,000-row table)

| Operation | Checkpoint A | Now | H2 (PG mode) now |
|---|---|---|---|
| Primary-key lookup, median | 0.082 ms | **0.070 ms** | 0.006 ms |
| Update by primary key | 0.09 ms | 0.08 ms | 0.02 ms |
| `count(*) where grp = 7`, plain index | 0.65 ms | 0.51 ms | 0.10 ms |
| Join through the index (`where a.id = 5`) | 0.9 ms | 0.82 ms | 0.14 ms |
| Self join on pk, 2,000 rows | 24 ms | 20 ms | 3.0 ms |
| Scan filter / group by / order by limit (no index) | 9.8 / 12 / 13.7 ms | 10.2 / 15.8 / 20.8 ms | 2.2 / 7.9 / 4.1 ms |
| Job-queue claim + complete | 1.6 ms | 1.8 ms | 0.06 ms |
| Concurrency, 1 / 4 / 16 connections (ops/s) | 25.5k / 78k / 97k | 25.7k / 81k / 97k | 204k / 212k / 228k |
| Errors in the concurrency run | 0 | 0 | 0 |

No regression from the M2.5-M2.8 features (scan/sort timings moved by noise, group by and order by about 20-50% up because the executor now carries more machinery per row; still tens of milliseconds at 100k rows). Cold start: engine 13 ms, first query 111 ms; empty database + first query 3.0 ms; migrated clone from a template 1.7 ms; 50 databases: 25 MB heap (H2: 23 MB). **Reset between tests** (new in M2.8): restore of the migrated state costs 0.04 ms when the test wrote nothing and is proportional to the data otherwise; a Boot context with Flyway, JPA validation and Lethe starts in 0.48 s (H2 in PostgreSQL mode, simplified migration: 0.41 s; PostgreSQL 16 through zonky: about 1.6 s).

## 4. Known gaps and deviations (what is *not* done)

* `SERIALIZABLE` isolation (M7); no table-level locks; DDL by one session is visible to others at once.
* PL/pgSQL: no cursors or `refcursor`, no transaction control inside functions, `%TYPE`/`%ROWTYPE`, several `OUT` parameters or `RETURNS record`; only `plpgsql` and `sql` languages; INSTEAD OF and TRUNCATE triggers, constraint triggers, transition tables.
* jsonb: no jsonpath, `jsonb_to_record`, GIN operator classes (a GIN index is accepted and ignored); `json` object key order for functions that build it is insertion order.
* Roles and `GRANT` are accepted and checked for existing names but not enforced; extensions are an allow-list; partitioned and inherited tables, `COPY`, `CREATE DOMAIN`, text search, updatable views are not there.
* Data-modifying CTEs: the main query still sees the rows the CTE wrote (PostgreSQL hides them).
* The reset between tests restores rows and sequences, not schema changes; tests of one context must not run in parallel.
* Index choice is by rule, not cost; no `EXPLAIN` beyond a stub; unindexed scans are 3-5x slower than H2.

## 5. Decision for the maintainer

Checkpoint B's criteria are met with one stated exception: 50 of 51 synthetic cases match, the 51st needs `SERIALIZABLE`, which the plan assigns to M7, so it stays outside this checkpoint. The next planned work is M3 (transactions and concurrency hardening) and the publication decisions (D5 licence, D8 identity, name check), all of which need the maintainer.
