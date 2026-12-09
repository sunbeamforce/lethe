# Corpus manifest

Public, redistributable material only. Every file is unmodified from its source archive. Fetched 2026-12-04 from Maven Central; archive SHA-1 verified against Maven Central's `.sha1`.

| Directory | Source artifact | Version | Archive SHA-1 | Files | Licence |
|---|---|---|---|---|---|
| `spring-batch/` | `org.springframework.batch:spring-batch-core` | 6.1.0 | verified | `schema-postgresql.sql`, `schema-drop-postgresql.sql`, `migration-2.2-postgresql.sql`, `migration-5.0-postgresql.sql`, `migration-6.0-postgresql.sql` | Apache License 2.0 |
| `spring-session/` | `org.springframework.session:spring-session-jdbc` | 4.2.0 | verified | `schema-postgresql.sql`, `schema-drop-postgresql.sql` | Apache License 2.0 |
| `quartz/` | `org.quartz-scheduler:quartz` | 2.5.2 | verified | `tables_postgres.sql` | Apache License 2.0 |
| `petclinic/` | Spring PetClinic, `https://github.com/spring-projects/spring-petclinic`, commit `1a87d29` (Spring Boot 4.2.0 parent) | cloned 2026-12-04 | git commit above | `schema-postgres.sql`, `data-postgres.sql` (from `src/main/resources/db/postgres/`) | Apache License 2.0 |

Apache-2.0 requires keeping licence and notice information when redistributing: the files are unmodified, this manifest names the source and licence, and the upstream licence text is that of the named projects. The Apache-2.0 text is `/LICENSE`; `NOTICE` in this directory names each origin (none of the source artifacts ships an upstream NOTICE, checked 2026-12-09).

Planned but **not yet approved for fetching**: Spring Integration, Spring Modulith, Spring Security JDBC/ACL, Spring Authorization Server, Flyway and Liquibase sample sets, captured client traffic.

Raw parser-spike output under `docs/compat/raw/parser-spike-*` contains short statement excerpts from the PostgreSQL regression-test-derived examples of antlr/grammars-v4 (`sql/postgresql/examples`, PostgreSQL License material). The example files themselves are not stored in this repo.
