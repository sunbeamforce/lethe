# Real-client scenarios: Hibernate, Flyway, Liquibase on H2 vs real Postgres 16, 2026-12-04

Method: `lethe-capture` runs each scenario against a fresh database of each candidate. A scenario must pass on the real-Postgres oracle (Postgres 16.16 in Docker); otherwise the scenario itself is broken (the first run caught a missing-Jackson bug in the JSON scenario this way). Clients: Hibernate ORM 7.3.13.Final, Flyway 13.13.0, Liquibase 5.0.4 (first run). **Re-run 2026-12-09 with Liquibase 4.24.0 (Apache-2.0; the 5.x line is under the Functional Source License and is no longer used as evidence): 17 of 17 scenarios pass on Lethe with the WebAssembly parser.** Raw output: `raw/client-scenarios-2026-12-04.md`. Informal, one machine.

| Scenario | Oracle | H2 (PG mode) | zonky (control) |
|---|---|---|---|
| hibernate: schema create, then validate | ok | ok | ok |
| hibernate: CRUD with identity and sequence ids, cascade, orphan removal | ok | ok | ok |
| hibernate: JPQL fetch join, paging, aggregates, `in` list | ok | ok | ok |
| hibernate: unique violation maps to SQLSTATE class 23 | ok | ok | ok |
| hibernate: optimistic lock conflict | ok | ok | ok |
| hibernate: pessimistic write with `SKIP LOCKED` | ok | ok | ok |
| hibernate: JSON column round trip | ok | ok | ok |
| hibernate: array column round trip | ok | ok | ok |
| hibernate: Instant and OffsetDateTime round trip | ok | ok | ok |
| flyway: Spring Batch + Session + Quartz schemas | ok | ok | ok |
| flyway: `timestamptz` type alias | ok | **FAIL** (unknown data type) | ok |
| flyway: partial / expression unique index | ok | **FAIL** (`lower(email)` expression index, `where`) | ok |
| flyway: `DO $$ ... $$` block | ok | **FAIL** (syntax error) | ok |
| liquibase: formatted SQL changelog | ok | ok | ok |
| liquibase: XML changelog with typical types | ok | ok | ok |

## Reading
- **Typical ORM and migration-tool use works on H2.** 9 of 9 Hibernate scenarios and the Spring/Quartz/Liquibase scenarios pass. A great deal of what a Spring Boot app does is abstracted by the dialect and by the tools' own database adapters (the SQL Hibernate sends to H2 differs from the SQL it sends to Postgres, which is why these pass).
- **Hand-written Postgres SQL does not work on H2.** All 3 failures are Postgres-specific DDL in hand-written migrations: the `timestamptz` alias, partial and expression indexes, and `DO` blocks. Together with the synthetic scripts (25 of 33 diverge: `RETURNING`, `ON CONFLICT DO UPDATE`, `LATERAL`, `generate_series`, advisory locks, ...), the divergence lives in **native queries and migrations written for Postgres**, not in what an ORM generates.
- **For Gate G0 criterion 3 and for the product's audience** this narrows the target: teams that write Postgres-specific migrations or native SQL and want them exercised in unit-style tests. Teams that stay inside Hibernate's portable subset are already well served by H2.
- **Silent difference to remember:** for the partial unique index, H2 does not fail silently here (it errors). The silent case found earlier was the synthetic script where the index statement was skipped.
- Caveats: scenarios were written by me to cover common Spring Boot practice, not sampled from real projects; PetClinic (a real public app) is the next check. pglite4j was not run here because it becomes unusable after the first SQL error (see `synthetic-2026-12-04.md`), and several scenarios include an expected error.
