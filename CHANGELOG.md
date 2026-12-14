# Changelog

All notable changes to this project are documented here. The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/); versions follow [Semantic Versioning](https://semver.org/) from 1.0. Until 1.0 (version 0.x means experimental) any release may change anything, and this file says what.

## [Unreleased]

### Added (toward 0.2.0)
* Feature probes: 176 small scripts (`lethe-bench/corpus/probes`) run on real PostgreSQL and on Lethe with strict comparison; the test (`FeatureProbesAgainstLetheTest`) fails when the set of probes that differ changes (`probe-baseline.txt`), and `tools/known-gaps.py` renders the generated page `docs/compat/known-gaps.md` (150 of 176 agree). The probes are a selection, not a coverage measure.
* Catalog and function coverage reports (`CatalogCoverageReportTest`, `FunctionSurfaceReportTest`, rendered by `tools/catalog-coverage.py` and `tools/function-coverage.py` into `docs/compat/catalog-coverage.md` and `docs/compat/function-coverage.md`): of the 209 relations in `pg_catalog` and `information_schema`, 60 match column for column and 139 are missing; of the 812 documented functions that can be called with sample arguments, 439 agree.
* `docs/compat/equivalence-dashboard.md` and `dashboard.json` (`tools/dashboard.py collect|render|check`): every measured agreement with PostgreSQL in one generated page, each with its denominator, comparison rule and source; the snapshot is committed so a release's numbers are reproducible.
* `docs/compat/version-gaps.md`: what the conformance suites report against PostgreSQL 18.7.0 and 19.0.0 with Lethe on its 17 profile (109 and 102 of 127 synthetic corpora match; `NOT NULL` as catalog rows, plans, new functions, `pg_lsn` formatting).
* `tools/regress`: a baseline of PostgreSQL's own regression scripts run through `psql` against real PostgreSQL and Lethe (cascade classification, a written relevance filter, report with false accepts and internal errors).

### Fixed (toward 0.2.0): no crashes, no internal errors
Measured with PostgreSQL's own regression scripts run through `psql` (tools/regress): scripts that made Lethe lose the connection 5 -> 0, internal errors (`XX000`) 133 -> 2.
* A stack or heap overflow is now an error of the statement (`54001` stack depth limit exceeded, `53200` out of memory) and the connection keeps working.
* `COPY (INSERT|UPDATE|DELETE|MERGE ... RETURNING) TO STDOUT`; `CREATE TABLE ... PARTITION OF` with column options (`NOT NULL`, `DEFAULT`, `PRIMARY KEY`, `UNIQUE`, `CHECK`); `DROP COLUMN` keeps partition keys right; `COMMENT ON CONSTRAINT ... ON DOMAIN`; partition bounds that call `current_timestamp`.
* `ctid` can be compared (`=`, `<`, `IN`, `ANY`); window `RANGE` frames over float and numeric keys handle infinities, NaN and offsets as PostgreSQL does.
* PL/pgSQL: functions returning `setof` a table, `OUT` and `INOUT` results, `FOREACH ... SLICE`, `returns setof table.column%TYPE`, `RETURN NEXT` of a variable, `MOVE FORWARD ALL`, `format()` of a trigger's `OLD` and `NEW`.
* Errors now carry PostgreSQL's SQLSTATE instead of an internal error: invalid JSON text, interval and timestamp overflow, numeric type modifiers (including negative scale), `regexp_instr`, `pg_size_bytes`, nested window calls. `GRANT ... ON LARGE OBJECT` and set-returning functions inside set-returning calls are refused by name (`0A000`).

### Changed (toward 0.2.0)
* **PostgreSQL profiles (ADRs 0024 and 0025):** the version Lethe behaves as is chosen by `-Dlethe.postgres.version`, else by a profile artifact on the class path (`lethe-profile-pg16`, `lethe-profile-pg17`, `lethe-profile-pg18` or `lethe-profile-pg19`: tiny jars with no code; two different ones on one class path are an error naming both), else **19, the new default (was 16)**. To keep the old behaviour add `lethe-profile-pg16` to the test dependencies. The 18 and 19 profiles are selectable now but behave as 17 until their differences are modelled, and parse with the PostgreSQL 17 grammar (no libpg_query release exists for 18 or 19 yet).
* **Decided (ADR 0024), not yet implemented:** Lethe supports every PostgreSQL major the PostgreSQL project still supports that it has a profile for; 0.2.0 adds profiles for 18 and 19 to 16 and 17, and a major is dropped only after its end of life (16: end of 2028).
* **Behaviour change (ADR 0023): the default text ordering is now an en_US-like order**, not byte order. `ORDER BY` on text, `<`, `>`, `BETWEEN`, `IN` and window or aggregate ordering follow the JDK collator for `en_US` (tertiary strength), with ties broken by code point so equality stays bytewise. Measured against a real PostgreSQL 16 with glibc `en_US.utf8`: ordinary text (letters, case, accents, digits) is ordered identically; text with punctuation and spaces agrees on about 95% of pairs, because glibc ignores punctuation at the first level and the JDK collator does not. To get the old behaviour for the whole JVM use `-Dlethe.collation=C`; for one column or expression use `COLLATE "C"`. `name` values and the catalogs (`pg_class.relname`, `information_schema`) stay in byte order, as in PostgreSQL. `pg_database.datcollate` and `datctype` report `en_US.utf8` (or `C`).
* The differential harness has a strict mode (`Strictness.STRICT`) that the conformance tests against real PostgreSQL now use: the whole SQLSTATE is compared, not only its class, and decimals keep their scale (doubles are compared to 15 significant digits, because the last digits of `exp`, `sin` and the like come from the platform's maths library). Strict comparison found 19 differing statements in 10 of the 127 synthetic corpora, all fixed below.
* Error codes now match PostgreSQL: `factorial` of a negative number (`22003`), `setseed` out of range (`22023`), `macaddr8` to `macaddr` out of range (`22003`), hash partition `modulus 0` and an out-of-range remainder (`42P16`), attaching a table to itself (`42P07`), window frame errors from the parser (`42P20`, which libpg_query does not report) and a `RANGE` offset with several `ORDER BY` columns (`42P20`), `SEARCH` and `CYCLE` columns missing from the WITH query (`42601`), duplicate unique or primary key constraint names in `CREATE TABLE` (`42P07`), an undefined column in a grouped query's `ORDER BY` expression (`42703` before the grouping error `42803`), and an ordered-set or hypothetical-set aggregate called without `WITHIN GROUP` (`42809`).
* Documentation: the page `docs/compat/gap-catalogue.md` is marked historical (it listed what the first test corpus needed in 2026-12-04, not what Lethe lacks today) and every page that called it the list of what is missing now points to the matrix and to what Lethe is not; the comparison rules and ADR 0022 describe the two comparison modes.
* **Behaviour fix:** a column declared with a domain now takes the domain's default when a row is made, as the server does, so `ALTER DOMAIN ... DROP DEFAULT` and `SET DEFAULT` reach existing tables (the default used to be copied into the column when the table was created), and `information_schema.columns.column_default` no longer shows a domain's default for the column. The constraints of a domain are evaluated in column order, like the server, instead of supplied columns first.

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
