# Bake-off, session 1 (2026-12-04): cold starts and warm operations

Raw output: `raw/bakeoff-session1-2026-12-04.txt`. Method: `bakeoff-method.md`. **One session on a busy laptop** (load average 6.7 before, 15.2 after, 12 cores; other sessions running builds and Docker): numbers are indicative, spread across sessions is still to be measured (ADR 0003 asks for three). Medians of 20 runs (5 warm-ups); p95 in the raw file.

## Cold start: fresh JVM to first answered query (median)
| Candidate | Whole process (wall) | In JVM, start() to first query |
|---|---|---|
| H2 (PG mode) | 159 ms | 114 ms |
| zonky default | 1074 ms | 839 ms |
| zonky tuned | 1019 ms | 782 ms |
| pglite4j | 1218 ms | 1116 ms |
| Testcontainers default | 1722 ms | 1490 ms |
| Testcontainers tuned | 2648 ms | 2316 ms |

## Warm operations (median, one warm JVM)
| Operation | H2 | zonky default | zonky tuned | TC default | TC tuned | pglite4j |
|---|---|---|---|---|---|---|
| Empty database + first query | 0.9 ms | 57 ms | 47 ms | 53 ms | 38 ms | n/a (one instance) |
| Apply public schemas (61 statements) | 6.6 ms | 82 ms | 69 ms | 151 ms | 77 ms | 1154 ms (once) |
| Migrated clone (`TEMPLATE`) | n/a | 70 ms | 65 ms | 47 ms | 35 ms | n/a |
| Reset: rollback after 100 inserts | 0.14 ms | 0.03 ms | 0.03 ms | 0.45 ms | 0.17 ms | 0.78 ms |
| Reset: truncate all tables after 100 inserts | 0.04 ms | 2.6 ms | 2.7 ms | 3.0 ms | 2.7 ms | 30.8 ms |

## What this says (and does not say)
- **Real Postgres costs tens of milliseconds per new database** (empty 38-57 ms, migrated clone 35-70 ms, schema apply 69-151 ms) against H2's under 1 ms (empty) and about 7 ms (schema apply). That is the per-database penalty a purpose-built in-memory engine could remove. Tuning helps real Postgres by somewhere between 7% and 49% depending on the operation (empty database 18-28%, schema apply 16-49%, clone 7-26%), which is within the noise of this loaded session, and nowhere near an order of magnitude.
- **JVM start dominates cold start.** H2's whole process takes 159 ms, so any engine on the JVM has a floor of about 100-150 ms; real Postgres adds roughly 0.7-1.5 s (zonky) or 1.4-2.3 s (Docker). A Lethe design can plausibly beat that by 5-10x, not by 10x+ of the JVM-inclusive figure.
- **Rollback-based test isolation costs sub-millisecond on every engine.** Suites that isolate tests with `@Transactional` rollback pay the per-database cost once per context, not per test; the benefit of fast creation shows for suites that create a database per test class (or per test). Rough scale: 293 classes x 50 ms is about 15 s with real Postgres against well under 1 s with H2.
- **Truncate is about 65x cheaper on H2** (0.04 ms vs 2.6-3.0 ms) but both are small in absolute terms.
- **pglite4j** is slow to start (about 1.1 s) and to apply the 61-statement schema (1.15 s), and it cannot create independent databases.
- **Tuned Testcontainers cold start (2.6 s) is slower than default (1.7 s)**: unexplained (tmpfs setup, command override, or noise from the loaded machine); do not read it as a real effect until repeated.

## Provisional read against Gate G0 (criteria fixed in ADR 0003; not a verdict)
- Criterion 1 (floor at least 10x better than every real-Postgres candidate on one axis): plausible on empty-database creation and migrated clone (40-70 ms today vs a possible floor of 1-5 ms), **not** on JVM-inclusive cold start. Needs the WP8 floor spike to measure.
- Criterion 2 (floor within 3x of H2): empty database needs about 2.7 ms or less and schema apply about 20 ms or less: plausible, unproven.
- Still unmeasured: memory per database, four parallel forks, concurrency and locking, footprint.
