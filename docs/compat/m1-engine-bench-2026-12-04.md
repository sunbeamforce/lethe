# Real-engine bake-off, first run (2026-12-04, M1.3)

One session, one machine under load (load average about 5), same JVM for Lethe and H2 (`LetheBenchTest`, `-Dlethe.bench=1`). **Indicative only**: ADR 0003 requires three sessions on different days with spread; that is M1.7. Lethe here is the real engine (catalog, MVCC, constraints, indexes, pgwire), not the M0 floor spike.

| Measure | Lethe (real engine) | H2 PG mode | G0 floor spike (M0) |
|---|---|---|---|
| Cold start: engine start + first database + first query | 127 ms (start 14, first query 113) | 68 ms | 1.65x H2 |
| Empty database + first query (median of 20) | 2.90 ms | 0.58 ms | 2.8-4.1 ms |
| Apply the three public schemas (61 statements) | 5.40 ms | 5.15 ms | not measured |
| Migrated clone + first query (`CREATE DATABASE ... TEMPLATE`) | **1.39 ms** | no templates | 3.3-4.0 ms; best real Postgres 35 ms |
| Reset: rollback after 100 inserts | 0.03 ms | 0.26 ms | 0.5-2.5x H2 |
| Reset: truncate all batch tables after 100 inserts | 0.32 ms | 0.05 ms | |
| Heap for 50 databases (increment over 0) | +9 MB (about 0.2 MB each) | +10 MB | about 0.2 MB each |

Reading against the G0 criteria: criterion 2 (within 3x of H2 on cold start, reset and per-database memory) holds for cold start (1.9x), rollback reset and memory (about 1.0x); the truncate-style reset is 6x H2 in relative terms but 0.3 ms in absolute terms (TRUNCATE claims every row individually). Clone is faster than the floor spike and about 25x faster than the best real-Postgres candidate from M0. The clone copies version records and rebuilds indexes (O(rows), not O(tables)); fine at these sizes, to be revisited if a benchmark with large tables says so.
