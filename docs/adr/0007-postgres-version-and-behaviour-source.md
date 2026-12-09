# 0007. Target Postgres version and where behaviour comes from (D3)

- Status: **accepted** by the maintainer on 2026-12-04 as recommended
- Date: 2026-12-04
- Decides: D3

## Context
The oracle in every measurement is Postgres 16.16 (Docker `postgres:16-alpine`, zonky 16.16.0 binaries), and the parser decision (ADR 0006) uses libpg_query tag 16-5.2.0. pglite4j runs 17.5, which already complicated one comparison.

## Decision (recommended)
1. **Target Postgres 16 first.** Move to 17 only after Gate G2, as an explicit milestone that bumps the oracle, libpg_query tag and compatibility matrix together.
2. **Behaviour is specified by the PostgreSQL documentation and verified by differential tests against a real server.** Do not copy PostgreSQL server source into the engine. libpg_query is used as a library (BSD-3-Clause; it contains code derived from PostgreSQL, PostgreSQL License): keep both licences and notices with any distribution.
3. When documentation and the real server disagree, the real server wins and the difference is recorded in the compatibility matrix.

## Consequences
Every compatibility claim names the Postgres version it was verified against. A pglite4j (17.5) comparison needs a Postgres 17 oracle run.
