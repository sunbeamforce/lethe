# Bake-off, session 1, stage 2 (2026-12-04): memory, parallel forks, concurrency, locking

Raw output: `raw/bakeoff-session1-stage2-2026-12-04.txt`. Method: `bakeoff-method.md`. Same busy laptop as stage 1; **load average 6.8 before and 26 after** (this driver, other sessions' builds and Docker), so treat everything as indicative and repeat in two more sessions.

## Memory with one open connection per migrated database
Engine memory = server process tree (zonky: postmaster found by its data directory, summed RSS, an upper bound because shared buffers are counted once per process) or container memory (`docker stats`, includes page cache; the tuned variant keeps its data directory on tmpfs, which counts as memory). In-process engines: JVM heap after GC.
| Candidate | 1 DB | 10 DBs | 50 DBs | Per DB (50) |
|---|---|---|---|---|
| H2 (JVM heap) | 6 MB | 8 MB | 16 MB | about 0.3 MB (JVM RSS 94 to 156 MB in total) |
| zonky default (server) | 59 MB | 147 MB | 485 MB | about 9 MB |
| zonky tuned (server) | 59 MB | 147 MB | 433 MB | about 8 MB |
| Testcontainers default (container) | 48 MB | 143 MB | 288 MB | about 5 MB |
| Testcontainers tuned, tmpfs (container) | 89 MB | 251 MB | 853 MB | about 16 MB |
| pglite4j (single instance, schema applied) | heap 405 MB, JVM RSS 767 MB | n/a | n/a | one instance only |

## Four parallel JVM forks, each: start, one migrated database, one query (median group wall time, 5 repetitions)
H2 223 ms; zonky 1.6-1.7 s (default and tuned alike); Testcontainers 3.2 s default and 4.2 s tuned (four containers at once); pglite4j 4.5 s (four WASM instances).

## Concurrency (one database, mixed insert+select, 3 s)
| Candidate | 1 connection | 4 | 16 | Errors |
|---|---|---|---|---|
| H2 | 11.4k ops/s | 21.6k | 32.9k | 0 |
| zonky default | 8.5k | 15.3k | 22.5k | 0 |
| zonky tuned | 8.4k | 16.3k | 19.9k | 0 |
| Testcontainers default | 5.6k | 11.1k | 18.4k | 0 |
| Testcontainers tuned | 5.0k | 6.5k | 10.9k | 0 |
| pglite4j | 220 ops/s (about 40x slower than zonky) | n/a (one connection per instance) | n/a | 0 |

## Locking and deadlocks
- A second `FOR UPDATE` on a row held by another session blocks until the holder commits, on every multi-connection candidate (returned at 705-712 ms after a 700 ms hold): correct.
- Deadlock between two sessions: every candidate resolves it by rolling one session back. **H2 after about 10 ms with SQLSTATE `40001`; real Postgres after about 1 s (its `deadlock_timeout`) with `40P01`.** Spring maps both families to a retryable concurrency failure, but code that matches the specific SQLSTATE or relies on the timing sees a difference.
- pglite4j: not testable (one connection per instance).

## Reading (provisional, not a Gate G0 verdict)
- **Per-database memory is where real Postgres loses most clearly:** about 5-16 MB of server memory per database with an open connection against H2's roughly 0.3 MB, a factor of 15-50. A purpose-built engine at H2-like footprint would be well over 10x lighter than real Postgres on this axis (criterion 1) and could stay within 3x of H2 (criterion 2), but that remains the engine-floor spike's job to demonstrate.
- **Parallel JVM forks amplify the per-process cost:** four forks take 1.6 s (zonky) to 4.2 s (Docker) against 0.22 s for H2. Suites that fork per module pay this on every module.
- **Throughput is not the weak point of real Postgres** (zonky is within 1.5x of H2 for this tiny workload); latency of creating databases and memory are.
- **pglite4j is the weakest on every resource axis** measured so far (405 MB heap and 767 MB RSS for one instance, 220 ops/s, 1.1 s start, no concurrency) in addition to the error-recovery failure; it is not a competitor for the "fast and light" niche at version 0.0.3.
- **Tuned Testcontainers uses far more memory** (tmpfs) and showed no speed benefit here; the "tuned" Docker variant is not a better baseline than default in this session.
- **Behavioural gap to remember:** H2's deadlock detection and SQLSTATE differ from Postgres (see above).
