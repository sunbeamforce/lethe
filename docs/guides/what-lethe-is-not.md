# What Lethe is not

Lethe is a database for **automated tests of applications that use PostgreSQL**. Read this before relying on it for anything else.

* **Not PostgreSQL.** It is a Java implementation that behaves like PostgreSQL 16, 17, 18 and 19 where the differential suites can tell the difference (`docs/compat/matrix.md`). Where it cannot match, it fails with a named error rather than answering differently, but the list of what it does not do yet is long (the known gaps are in `docs/compat/known-gaps.md`, what it refuses is in the matrix, `docs/compat/matrix.md`, section "Refused with a named error"; the PostgreSQL 17 gaps are in `docs/compat/pg17-known-gaps.md`). If a test passes on Lethe and fails on PostgreSQL, that is a bug; please report it.
* **Not a production database or a durable store.** Data lives in memory and disappears with the JVM. No write-ahead log, no crash recovery, no replication, no backup, no `pg_dump` compatibility beyond what tests read.
* **Not a security boundary.** Authentication is `trust`; roles, grants and row-level security are emulated for test behaviour, and resource limits and side channels are not modelled. Never bind it to a public address or put real data in it (`SECURITY.md`).
* **Not a benchmark of PostgreSQL.** Plans, costs and timings are modelled, not copied, and `EXPLAIN` is exact for the shapes listed and refused otherwise. Do not tune production queries with it.
* **Not a way to test PostgreSQL extensions.** The extensions that a test commonly needs and that are on the allow-list work (see the matrix); anything else (PostGIS, pgvector, TimescaleDB, other procedural languages) is refused. If your application depends on them, use a real PostgreSQL for those tests.
* **Not multi-process.** One JVM, one engine: tests in other processes cannot share a Lethe database unless they connect through its loopback port.
* **Not parallel within one test context.** Tests that share a Spring context share a database and must not run in parallel; the reset between tests needs a quiet database.
* **Not a replacement for one real-PostgreSQL run.** The suggested set-up is Lethe for the fast inner loop and the same tests against real PostgreSQL (Testcontainers or similar) in CI before release.
