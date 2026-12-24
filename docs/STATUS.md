# Status

**Date:** 2026-12-24. **Phase:** `0.1.0` (experimental) is released on Maven Central. `0.2.0` is prepared on `release/0.2` and is being released on 2026-12-24 (the changelog section `[0.2.0]` lists everything): PostgreSQL 16 to 19 profiles (default 19), an en_US-like default collation, SQL/JSON, `JSON_TABLE`, `MERGE ... RETURNING`, `RETURNING OLD/NEW`, `CREATE AGGREGATE`, `pg_get_viewdef` and `pg_get_functiondef`, the extensions and catalog registry, table inheritance, foreign data and foreign tables, replica identity and publications (row filters and column lists included), dropped-column numbering, and EXPLAIN of `NOT EXISTS` (PostgreSQL 16 to 18, narrow). Checked locally before the tag: the four-profile suite, the staged bundle (`validate-bundle`) and the consumer smoke test. The owner steps (approval of the `central-release` environment, Publish in the Portal) stay with the maintainers.

## What works
* An in-memory PostgreSQL-compatible engine behind the PostgreSQL wire protocol, used with the unchanged `pgjdbc` driver, Flyway, Liquibase and Hibernate; a JUnit 5 extension and Spring Boot 3.2+ and 4.x starters.
* Differential evidence against real PostgreSQL 16.16, 17.12, 18.7 and 19.0 (0.2 work: all 160 synthetic statement corpora (171 of 179 feature probes agree) agree on every profile; 0.1.0 numbers below were measured on 16 and 17): 127 synthetic statement corpora, 296 lock scenarios, 217 multi-session scripts and 8 public schema scripts identical; the Hibernate ORM subset, the Spring Data examples and Spring PetClinic give the same outcomes on Lethe as on PostgreSQL. Details: [compat/matrix.md](compat/matrix.md), [compat/g2-report.md](compat/g2-report.md).
* CI (`.github/workflows/ci.yml`) is green on Linux x86-64 and arm64 (JDK 17, 21, 25), macOS arm64, Windows, and builds the optional native parser on four platforms; see [compat/ci-claims.md](compat/ci-claims.md) for exactly what is claimed.
* `EXPLAIN` prints exact plans for the shapes it models (single-table queries, two-table inner, left and right joins) and refuses the rest with SQLSTATE `0A000`.

## Release state
* `0.1.0` is on Maven Central (group `com.sunbeamforce`), signed with the key in [SECURITY.md](../SECURITY.md); a fresh consumer project resolves and passes from Central. The release is cut by a tag and checked by [RELEASING.md](RELEASING.md).
* Not done yet: the legal review of the contributor agreement and the trademark text (until then outside contributions are not accepted), and the evidence listed under "Evidence still missing" in the [roadmap](ROADMAP.md).

## Known limits
See [guides/what-lethe-is-not.md](guides/what-lethe-is-not.md), [compat/known-gaps.md](compat/known-gaps.md), [compat/matrix.md](compat/matrix.md) (section "Refused with a named error") and [compat/pg17-known-gaps.md](compat/pg17-known-gaps.md). Windows and macOS are covered by smoke jobs (build and unit tests), not by differential tests against a real PostgreSQL.

## Decisions in force
Owner and copyright: Sunbeamforce Limited ([ADR 0018](adr/0018-ownership-and-maven-namespace.md)); Maven group `com.sunbeamforce`; licence Apache-2.0 with outside contributions under a contributor agreement ([ADR 0019](adr/0019-licence-and-contribution-terms.md)); the default parser is PostgreSQL's own compiled to WebAssembly ([ADR 0020](adr/0020-webassembly-parser-default.md), [ADR 0021](adr/0021-chicory-relocated-inside-lethe-sql.md)). Roadmap: [ROADMAP.md](ROADMAP.md).
