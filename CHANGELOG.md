# Changelog

All notable changes. Until 1.0 any release may change anything; the list below says what. Versions follow semantic versioning from 1.0.

## 0.1.0 (unreleased)

First public release. Experimental.

* A PostgreSQL 16 and 17 compatible in-memory database for the JVM: SQL and types, MVCC transactions up to SERIALIZABLE, all table and row locks, advisory locks, catalogs and `information_schema`, roles and row-level security, PL/pgSQL, large objects, partitions, `MERGE`, full text search; behaviour checked against real servers (`docs/compat/matrix.md`).
* pgwire server (simple and extended protocol, COPY, LISTEN/NOTIFY, cancel requests) usable with the normal PostgreSQL JDBC driver, Flyway, Liquibase, Hibernate, jOOQ and others.
* JUnit 5 extension (`lethe-junit`), Spring Boot 3.2+ and 4.x starters, snapshot restore between tests.
* The SQL parser is PostgreSQL's own, compiled to WebAssembly and run in pure Java (default; no native code; the runtime is embedded and relocated inside `lethe-sql`, so it cannot clash with another version in your build); the optional `lethe-parser-native` module runs the native library (`-Dlethe.parser=native`).
* Evidence: Hibernate ORM subset, Spring Data examples and Spring PetClinic produce the same outcomes on Lethe as on real PostgreSQL 16 and 17 (`docs/compat/g2-report.md`).
* Known limits: `docs/guides/what-lethe-is-not.md`; Kotlin 2.2 or later is needed to compile against the Lethe classes from Kotlin.
