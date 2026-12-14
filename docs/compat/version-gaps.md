# PostgreSQL 18 and 19: what differs from Lethe's 17 profile

Measured on 2026-12-14. Lethe 0.2.0-SNAPSHOT supports PostgreSQL 16 and 17 ([ADR 0007](../adr/0007-postgres-version-and-behaviour-source.md)); PostgreSQL 18 was released on 2025-09-25 and PostgreSQL 19 on 2026-11-19. This page records what the conformance suites report when the real server is 18.7.0 or 19.0.0 and Lethe runs its closest profile (17). It is a measurement of the gap, not support for either version.

Reproduce: `mvn test -pl lethe-testkit,lethe-sql,lethe-engine,lethe-server,lethe-bench,lethe-conformance -Dtest='com.sunbeamforce.lethe.conformance.*Test' -Dmaven.test.failure.ignore=true -Dzonky.binaries.version=18.7.0 -Dlethe.test.postgres.version=17 -DargLine="-Dlethe.oracle=zonky-c"` (and `19.0.0`); the synthetic report is `lethe-conformance/target/lethe-synthetic.md`.

| Suite | Oracle 16.16 / 17.12 | Oracle 18.7.0 | Oracle 19.0.0 |
|---|---|---|---|
| Synthetic corpora that match strictly (of 127) | 127 | 109 | 102 |
| Differing statements (of about 7,700) | 0 | 39 in 18 corpora | 70 in 25 corpora |
| Feature probes that agree (of 176) | 150 | 149 | 149 |
| Conformance tests that fail (of 55) | 0 | 3 | 3 |

The three failing tests at both versions are the synthetic corpora, the probe baseline (one more probe differs) and `StemmerDifferentialTest` (the English stemmer's output differs from the newer servers').

## What differs on PostgreSQL 18 (39 statements)

| Theme | Statements | What changed |
|---|---|---|
| `NOT NULL` constraints are catalog rows | 17 | PostgreSQL 18 stores every `NOT NULL` as a row of `pg_constraint` (`contype = 'n'`, names such as `t_id_not_null`), so catalog and `information_schema` queries that list constraints return more rows |
| Plans (`EXPLAIN`) | 9 | the planner's choices changed; Lethe prints exact plans only for the shapes it models |
| New functions | 3 | `min` and `max` on `bytea`, `array_sort`, among others |
| Other | 10 | a new column in `pg_class` (34 columns instead of 33); one more predefined role (16 instead of 15 `pg_` roles); `CREATE UNLOGGED TABLE ... PARTITION BY` is now an error; XPath errors carry a different SQLSTATE (`10608`) |

## What differs additionally on PostgreSQL 19 (31 more statements)

* More plan differences (26 in all).
* `pg_lsn` is printed with eight-digit zero-padded halves (`1/00000002`, not `1/2`), which affects every `pg_lsn` value.
* A duplicate enum label raises `42710` (Lethe: `23505`); `GRANT ... GRANTED BY` is accepted for a role the session is not; `log_min_messages` reports its value in upper case; some `pg_settings` rows differ.

## What this means for the 0.2.0 plan

The gap to PostgreSQL 18 and 19 is **small in the corpora we have** (a few dozen statements), concentrated in catalog contents (`NOT NULL` rows), plan output, and new functions. Neither version has a Lethe profile yet: the version policy decision (plan M10, D8) and the work to add the two profiles come next. The numbers above are the baseline the profiles are measured against.
