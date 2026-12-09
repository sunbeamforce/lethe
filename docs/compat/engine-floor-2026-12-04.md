# Engine-floor spike (M0 WP8), 2026-12-04

**What this is.** A throwaway toy server (363 lines of Kotlin: 165 for the wire protocol, 142 for the toy SQL, 56 for the store and the candidate adapter in `lethe-bench/.../floor/`) that speaks the PostgreSQL wire protocol on a loopback port and keeps strings in copy-on-write maps. No real parser, types, constraints, indexes, transactions, locks or catalog. Real **pgjdbc** and real **Hibernate 7.3** talk to it unchanged. It measures the **floor**: what creating, cloning and holding a database cost when nothing else is in the way. A real engine can only be slower and heavier than this. It is not a design.

## 1. Feasibility answers (the riskiest unknown of M2)
- **Real pgjdbc works against a hand-written wire server on the first run.** Verified: startup, simple and extended query, prepared statements with text and **binary** int parameters, text and binary int results, `RETURN_GENERATED_KEYS` (pgjdbc appends `RETURNING`), named server-side statements, `BEGIN`/`COMMIT`/`ROLLBACK`, `CREATE DATABASE ... TEMPLATE` through the same driver (`FloorSmokeTest`).
- **Real Hibernate 7.3 does persist, find, update and delete** through it (`FloorHibernateTest`) with the PostgreSQL dialect and **metadata access switched off**. Not yet tested: Hibernate schema validation and Flyway/Liquibase, which use `DatabaseMetaData` and large `pg_catalog` queries: that is the real M2 work and the main remaining risk.
- **What the client needs at connect time** (observed by tracing): the server answers `SSLRequest` with `N`, then the startup message with `AuthenticationOk`, `ParameterStatus` for `server_version`, `server_encoding`, `client_encoding`, `DateStyle`, `TimeZone`, `integer_datetimes`, `standard_conforming_strings`, `IntervalStyle`, `BackendKeyData` and `ReadyForQuery`. pgjdbc then sends only `SET application_name = 'PostgreSQL JDBC Driver'`. Hibernate (metadata off) adds `SHOW TRANSACTION ISOLATION LEVEL`, `select current_schema()` and `select current_catalog`. Parameter types arrive in `Parse` and Bind format codes can be binary, so the engine needs a binary codec for the common types from day one.

## 2. Numbers (one session, load average about 17, medians; session-1 medians for the others)
| | Floor spike | H2 | zonky | Testcontainers | pglite4j |
|---|---|---|---|---|---|
| Cold start, JVM to first query (in-JVM) | 188 ms | 114 ms | 782-839 ms | 1490-2316 ms | 1116 ms |
| Empty database + first query | 4.1 ms | 0.9 ms | 47-57 ms | 38-53 ms | n/a |
| Apply public schemas (61 statements) | 10.5 ms | 6.6 ms | 69-82 ms | 77-151 ms | 1154 ms |
| Migrated clone + first query | 3.3 ms | n/a | 65-70 ms | 35-47 ms | n/a |
| Reset: rollback / truncate after 100 inserts | 0.07 / 0.10 ms | 0.14 / 0.04 ms | 0.03 / 2.6 ms | 0.2-0.5 / 2.7-3.0 ms | 0.78 / 30.8 ms |
| Memory, 50 migrated databases with an open connection | heap 16 MB (about 0.2 MB per DB) | heap 16 MB (about 0.3 MB per DB) | server 433-485 MB (8-9 MB per DB) | container 288-853 MB (5-16 MB per DB) | one instance, 767 MB RSS |
| Four parallel JVM forks (group wall) | 341 ms | 223 ms | 1.6-1.7 s | 3.2-4.2 s | 4.5 s |
| Throughput, 1 / 4 / 16 connections | 5.8k / 17.8k / 32.7k ops/s | 11.4k / 21.6k / 32.9k | 8.4k / 16k / 20-22k | 5-5.6k / 6.5-11k / 11-18k | 220 / n/a / n/a |
Locks and deadlock detection: **not implemented** in the toy, so nothing is claimed (the numbers for them in the raw file are meaningless for this candidate).

## 3. Ratios against the ADR 0003 criteria (provisional; the floor is a lower bound)
- **Criterion 1 (floor at least 10x better than every real-Postgres candidate, default and tuned, on at least one axis):** per-database memory is clearly met (heap increment about 0.2 MB per database vs 5-16 MB, 25x or more); migrated clone is met narrowly (3.3 ms vs 34.8 ms for the best real candidate, Testcontainers tuned: 10.7x, and 8.6x on another floor run: **sensitive to noise**); empty-database creation is just short (9.2x vs Testcontainers tuned, 11-14x vs the others). Cold start: 4-12x. Verdict: **met on memory, borderline on clone, not met on JVM-inclusive cold start.**
- **Criterion 2 (floor within 3x of H2 on cold start, clone/reset and per-database memory):** cold start 1.65x (wall 1.6x), reset 0.5-2.5x, memory 1.0x: **met.** Not in the criterion but worth stating: empty-database creation is 4.7x H2 because every new database costs a TCP connect, authentication and a first round trip over the wire.
- **Schema apply**: 10.5 ms is 1.6x H2 and 7-14x better than real Postgres.

## 4. What a real engine adds to the floor (estimates, not measurements)
- A real parser: libpg_query costs about 30 microseconds per statement (11 ms for the 356-statement corpus), so about 2 ms for the 61-statement schema.
- Analyzer, catalog, executor, typed storage, constraints, indexes, transactions: unknown; if they cost 100-500 microseconds per DDL statement, schema apply moves to roughly 15-40 ms, which is 2-6x H2 and still 2-10x better than real Postgres.
- Per-database memory will grow with catalogs (pg_class and friends) and indexes; the design must share catalogs and storage copy-on-write between a template and its clones, or the 0.2 MB figure will not survive.
- The wire path is a floor in itself (about 4 ms per new database); an in-process pipe through pgjdbc's `socketFactory` property could remove TCP and keep real pgjdbc.

## 5. Caveats
Single noisy session (load average 17), one machine; the floor's own empty-database median varied 2.8-4.1 ms across two runs; the memory comparison mixes JVM heap (floor, H2) with server or container memory (real Postgres), which favours the in-process engines for the same reason a user's JVM would; the toy cannot answer correctness questions at all (that is the differential harness and the rest of M1-M5); locking, MVCC and catalogs are untested.
