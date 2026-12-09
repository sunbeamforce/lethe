# Corpus first look, 2026-12-04 (informal)

Scripts: Spring Batch 6.1.0, Spring Session JDBC 4.2.0 and Quartz 2.5.2 PostgreSQL schemas (see `lethe-bench/corpus/MANIFEST.md`). Applied to a fresh database of real Postgres 16.16 (zonky, tuned) and H2 2.5.252 (`MODE=PostgreSQL`) by `CorpusFirstLookTest`.

| Script | Applies on Postgres 16 | Applies on H2 | Columns | Type names differing |
|---|---|---|---|---|
| quartz/tables_postgres.sql | yes (43 statements) | yes (43) | 79 | 4 (`bytea` vs `binary varying`) |
| spring-batch/schema-postgresql.sql | yes (9) | yes (9) | 44 | 10 (`timestamp` vs `timestamp without time zone`; `text` vs `character varying`) |
| spring-session/schema-postgresql.sql | yes (5) | yes (5) | 10 | 1 (`bytea` vs `binary varying`) |

Reading (per ADR 0005): all differences are type-name aliases except possibly `text` vs `character varying`, which needs a length-behaviour test. **No behavioural divergence found on this group.** This group is weak evidence either way: plain DDL is the easy case. The decisive evidence has to come from the synthetic feature scripts and captured client traffic.
