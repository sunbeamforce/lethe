# 0004. Bake-off candidate versions (pinned 2026-12-04)

- Status: accepted
- Date: 2026-12-04
- Decides: part of D7 and the WP2 candidate set

## Context
The bake-off (M0 WP2/WP4) must run the same versions every time, and results must name them. The maintainer approved this download list on 2026-12-04 (Testcontainers 2.x line chosen).

## Decision
Pin these versions in the parent `pom.xml`. Real Postgres is **16** for every candidate (Docker image `postgres:16-alpine`, zonky binaries 16.16.0).

| Candidate / artifact | File | Size | SHA-256 | Licence (as known) |
|---|---|---|---|---|
| PostgreSQL JDBC driver (pgjdbc) | `postgresql-42.7.15.jar` | 1.2 MB | `9776fca62dfc84f312d5c1aff9791f6f3cf56d518a8eca4a3a8dca7a95ef8881` | BSD-2-Clause |
| H2 Database | `h2-2.5.252.jar` | 2.6 MB | `90b11dc413da82070ef15fc943282c1408e6ffd34fa68998335fea8603b5ff20` | MPL-2.0 / EPL-1.0 |
| Testcontainers core | `testcontainers-2.0.5.jar` | 17.0 MB | `0466f481343d5f350a91274cd7bf984308cbaf90d706247fd1cf4b1a8010c2e1` | MIT |
| Testcontainers PostgreSQL module | `testcontainers-postgresql-2.0.5.jar` | 0.0 MB | `8dbfb2fda977eb813ed1188ce02f098b8b634910eeab220568d54d6bd5b7ce9f` | MIT |
| zonky embedded-postgres | `embedded-postgres-2.2.3.jar` | 0.1 MB | `dddadc65a7d097da413ef04360135f8252f5124f982e6b0cff619a862653e143` | Apache-2.0 |
| zonky Postgres 16.16.0 binaries, darwin-arm64v8 | `embedded-postgres-binaries-darwin-arm64v8-16.16.0.jar` | 59.1 MB | `f8c8cbd962a25a15e918fe094813a9ad48e6c99e0c9e93a1cf98b986cb840dd7` | PostgreSQL License |
| zonky Postgres 16.16.0 binaries, linux-amd64 | `embedded-postgres-binaries-linux-amd64-16.16.0.jar` | 14.0 MB | `585c1697098e5fbc8716b26901cdb3a829e6f3be5b5efa13dfe87b7e5cc55f5b` | PostgreSQL License |
| pglite4j JDBC | `pglite4j-jdbc-0.0.3.jar` | 0.0 MB | `81f7c153a491c83b7280e984f6d265935b8057d0a7c5267fe32c5eb0e746d9e3` | UNVERIFIED (pom states none; check the repository before reuse) |
| pglite4j (WASM Postgres) | `pglite4j-0.0.3.jar` | 8.9 MB | `0d304273c23d5c32d408231cf01573068e7b9b24f90a496383cfbb5b837ee4a5` | UNVERIFIED (as above) |
| Chicory runtime (pulled in by pglite4j, resolved 1.6.1) | `runtime-1.6.1.jar` | 0.1 MB | `ee995e76d4fa770085f232680c2b00d72642b37509eec61112d99e047076c7f7` | Apache-2.0 |

Not Maven artifacts: Docker image `postgres:16-alpine` (already present locally, 412 MB; record its digest with each run).

## Findings recorded while pinning
- zonky `embedded-postgres` 2.2.3 declares binaries only for windows-amd64, darwin-amd64, linux-amd64 and linux-amd64-alpine. On Apple Silicon it would silently run the x86 binary under Rosetta, which would distort every timing. We add `embedded-postgres-binaries-darwin-arm64v8` explicitly and the bake-off must assert the architecture of the Postgres process it started.
- pglite4j resolves Chicory 1.6.1 (Maven Central's latest is 1.7.5); the bake-off uses what pglite4j 0.0.3 declares, because that is what a user gets.
- pglite4j 0.0.3 states no licence in its pom: verify in its repository before any code or data from it is reused. Using it as a benchmark target needs no copying.
- Resolved on a machine with Maven Central reachable; the first online resolve added about 0.12 GiB to `~/.m2`.

## Consequences
Any version change is a new ADR. Checksums let a later run prove it used the same bytes.
