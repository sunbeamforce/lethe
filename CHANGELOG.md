# Changelog

All notable changes to this project are documented here. The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/); versions follow [Semantic Versioning](https://semver.org/) from 1.0. Until 1.0 (version 0.x means experimental) any release may change anything, and this file says what.

## [Unreleased]

## [0.1.0] - 2026-12-13

First public release. Experimental.

### Added
* A PostgreSQL 16 and 17 compatible in-memory database for the JVM: SQL and types, MVCC transactions up to SERIALIZABLE, all table and row locks, advisory locks, catalogs and `information_schema`, roles and row-level security, PL/pgSQL, large objects, partitions, `MERGE`, full text search; behaviour checked against real servers ([compatibility matrix](docs/compat/matrix.md)).
* A PostgreSQL wire-protocol server (simple and extended protocol, `COPY`, `LISTEN`/`NOTIFY`, cancel requests) usable with the normal PostgreSQL JDBC driver, Flyway, Liquibase, Hibernate and other PostgreSQL clients (jOOQ is not yet checked).
* A JUnit 5 extension (`lethe-junit`), Spring Boot 3.2+ and 4.x starters, and snapshot restore between tests.
* The SQL parser is PostgreSQL's own, compiled to WebAssembly and run in pure Java (default; no native code; the runtime is embedded and relocated inside `lethe-sql`, so it cannot clash with another version in your build). The optional `lethe-parser-native` module runs the native library (`-Dlethe.parser=native`).
* Evidence: the Hibernate ORM subset, the Spring Data examples and Spring PetClinic produce the same outcomes on Lethe as on real PostgreSQL 16 and 17 ([G2 report](docs/compat/g2-report.md)); what CI proves is in [ci-claims.md](docs/compat/ci-claims.md).

### Known limits
See [what Lethe is not](docs/guides/what-lethe-is-not.md). Kotlin 2.2 or later is needed to compile against the Lethe classes from Kotlin (Java is not affected).

[Unreleased]: https://github.com/sunbeamforce/lethe/compare/v0.1.0...HEAD
[0.1.0]: https://github.com/sunbeamforce/lethe/releases/tag/v0.1.0
