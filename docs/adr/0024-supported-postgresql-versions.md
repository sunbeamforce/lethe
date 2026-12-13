# 0024. Which PostgreSQL versions Lethe supports

- Status: accepted by the maintainer on 2026-12-14 (decision D8 of the 0.2.0 plan)
- Date: 2026-12-14
- Refines: ADR 0007 (which targeted PostgreSQL 16 first, then 17); ADR 0010 (the supported version matrix)

## Context
Lethe supports PostgreSQL 16 and 17. PostgreSQL 18 was released on 2025-09-25 and PostgreSQL 19 on 2026-11-19, and a new major arrives every September. The PostgreSQL project supports each major for five years after its release ([versioning policy](https://www.postgresql.org/support/versioning)); a vendor schedule that mirrors it ends 15 at the end of 2027, 16 at the end of 2028, 17 at the end of 2029 and 18 at the end of 2030 (exact months not confirmed here). Measured on 2026-12-14 with Lethe on its 17 profile against real servers (docs/compat/version-gaps.md): 109 of 127 synthetic corpora match PostgreSQL 18 and 102 match 19; the differences are `NOT NULL` constraints stored as `pg_constraint` rows, plan output, new functions, `pg_lsn` formatting and a few new restrictions. Each added profile costs about 3 to 5 working days (an estimate) and one more differential job in CI.

## Decision
1. **Lethe supports every PostgreSQL major that the PostgreSQL project itself still supports and that Lethe has a profile for.** A team whose production database is on a supported major can test on Lethe.
2. **0.2.0 supports 16, 17, 18 and 19.** Profiles for 18 and 19 are added in the 0.2.0 work.
3. **A major is dropped only after its end of life** (16: end of 2028), announced in the changelog one minor release ahead.
4. **A new major gets a profile within one minor release of its general availability.** Budget: about one profile per year, one to two weeks.
5. Every supported major has its own oracle in the conformance suites and its own differential job in CI; a number on the dashboard names the major it was measured on.

## Consequences
* The 0.2.0 plan includes the 18 and 19 profiles (workstream W7) and grows by about two profiles of work.
* The default profile (what `lethe.postgres.version` means when unset) is a separate decision.
* CI gains differential jobs for 18 and 19 (free on a public repository, slower).
