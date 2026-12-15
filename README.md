# Lethe

[![CI](https://github.com/sunbeamforce/lethe/actions/workflows/ci.yml/badge.svg)](https://github.com/sunbeamforce/lethe/actions/workflows/ci.yml) [![License](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](LICENSE) [![Maven Central](https://img.shields.io/maven-central/v/com.sunbeamforce/lethe-junit)](https://central.sonatype.com/namespace/com.sunbeamforce) ![Status](https://img.shields.io/badge/status-experimental-orange.svg)

A PostgreSQL-compatible database that runs **inside your test JVM**: no Docker, no downloaded server, no install. Your tests talk to it with the normal `pgjdbc` driver, Flyway, Liquibase or Hibernate, and it behaves like PostgreSQL (16, 17, 18 or 19, your choice; 19 by default) where it matters: SQL, types, locking, isolation, catalogs, roles and privileges, row level security, `EXPLAIN` for the shapes it models.

> **Status: experimental, version 0.1.0.** Everything here is verified against real PostgreSQL 16.16, 17.12, 18.7 and 19.0 servers, but the API and behaviour may still change between 0.x releases. Not a security boundary and not for production data: see [what Lethe is not](docs/guides/what-lethe-is-not.md).

Not affiliated with or endorsed by the PostgreSQL project. PostgreSQL is a trademark of the PostgreSQL Community Association of Canada.

## Why

Tests that run on H2 or HSQLDB in PostgreSQL mode and production on PostgreSQL diverge silently: partial indexes, locking, `DO` blocks, `information_schema`, `jsonb`, migrations that never ran against the test database. Testcontainers and embedded-server tools fix that by running a real server, at the price of Docker or a downloaded binary. Lethe is the third way: an engine written for the JVM that speaks the PostgreSQL wire protocol, starts quickly (about 0.25 s from JVM start to the first answered query, measured in [docs/compat/benchmark-refresh-2026-12-09.md](docs/compat/benchmark-refresh-2026-12-09.md)), gives every test class (or test) a fresh migrated database, and says so loudly when it does not support something.

## How you use it

Add Lethe and the PostgreSQL JDBC driver as test dependencies (Maven; JUnit 5 itself is assumed to be there already):

<!-- verified-by: tools/consumer-smoke/maven/pom.xml -->
```xml
<dependency>
  <groupId>com.sunbeamforce</groupId>
  <artifactId>lethe-junit</artifactId>
  <version>0.1.0</version>
  <scope>test</scope>
</dependency>
<dependency>
  <groupId>org.postgresql</groupId>
  <artifactId>postgresql</artifactId>
  <version>42.7.7</version>
  <scope>test</scope>
</dependency>
```

Gradle: `testImplementation("com.sunbeamforce:lethe-junit:0.1.0")` and `testImplementation("org.postgresql:postgresql:42.7.7")`. The driver is not pulled in for you: Lethe is reached through the normal driver, so use the one your application uses. Spring Boot projects use the starter instead (below). To keep every Lethe module on one version import the `com.sunbeamforce:lethe-bom` bill of materials. Requires JDK 17 or later.

JUnit 5 (here with Flyway for the migrations; any tool that takes a JDBC URL works the same way, and [Getting started](docs/guides/getting-started.md) has a complete example without Flyway):

<!-- verified-by: tools/consumer-smoke/maven/src/test/java/smoke/FlywayRecipeTest.java -->
```java
@LetheTest
class FlywayRecipeTest {
    @BeforeAll
    static void migrate(Lethe lethe) {
        Flyway.configure().dataSource(lethe.jdbcUrl(), lethe.username(), lethe.password()).load().migrate();
    }
}
```

Spring Boot 3 or 4: add `com.sunbeamforce:lethe-spring-boot-starter` (Boot 4: `lethe-spring-boot4-starter`) version `0.1.0` and the PostgreSQL driver as test dependencies. The context gets a Lethe `DataSource`; `@DataJpaTest` and friends keep it; the database goes back to its migrated state after every test. Switch it off with `lethe.enabled=false`; keep state between tests with `lethe.reset-between-tests=false`.

Choosing the parser: the default is the WebAssembly parser inside `lethe-sql`, nothing to configure. The optional native parser is the extra module `lethe-parser-native` plus `-Dlethe.parser=native` (details in [the guide](docs/guides/using-lethe-in-tests.md#the-parser-and-the-jvm)).

Standalone: `java -cp ... com.sunbeamforce.lethe.server.MainKt [port]` starts a loopback-only server (default port 5433); see [Running a standalone server](docs/guides/standalone-server.md).

## What it covers

* **SQL and types:** a wide PostgreSQL dialect (CTEs, window functions, `MERGE`, `ON CONFLICT`, `RETURNING`, arrays, ranges, `jsonb` with SQL/JSON (`JSON_TABLE`, `JSON_QUERY`, jsonpath), enums, domains, partitions, generated columns, full text search, geometric and network types), PL/pgSQL, triggers, cursors, `COPY` forms.
* **Transactions and locks:** MVCC, `READ COMMITTED`, `REPEATABLE READ`, `SERIALIZABLE` (with the server's read/write dependency rules), all eight table lock modes, row locks with `SKIP LOCKED`/`NOWAIT`, advisory locks, deadlock detection.
* **Catalogs:** `pg_catalog` and `information_schema` as queryable tables for what Flyway, Liquibase, Hibernate and drivers read; sizes and `ctid` follow the server's physical layout model.
* **Security model:** roles, ownership, `GRANT`/`REVOKE`, default privileges, `SECURITY DEFINER`, row level security.
* **`EXPLAIN`:** exact plans for single-table queries and two-table inner, left and right joins; **everything else is refused with a named error (SQLSTATE `0A000`), never printed wrong**. `-Dlethe.explain=approximate` brings back a best-effort plan.

## How we know it matches

Behaviour is derived from the PostgreSQL documentation and checked statement by statement against real PostgreSQL 16.16, 17.12, 18.7 and 19.0 servers (never from their source code): 148 SQL corpora compared on result sets, column types, update counts and the exact SQLSTATE (decimals with their scale, doubles to 15 digits); hundreds of generated lock scenarios and multi-session scripts with observed blocking; a schedule fuzzer for `SERIALIZABLE`; migration scripts from public open-source projects. Results and the known differences are in [docs/compat/](docs/compat/). An unsupported construct fails with a named error; where Lethe knowingly differs, the compat pages say so.

## Limits to know about

* PostgreSQL 16 to 19, one version per JVM, chosen by a `lethe-profile-pgNN` dependency or `-Dlethe.postgres.version` (default 19; [how](docs/guides/compatibility-and-versioning.md)); not a performance benchmark of PostgreSQL; only a few extensions (`citext`, `hstore`, `pg_trgm`, `unaccent`, `pgcrypto`, `uuid-ossp`, `btree_gin`, `btree_gist`, `pg_stat_statements`), no replication, no persistence (data lives in memory).
* `EXPLAIN` is exact or refused; costs are modelled, not copied.
* Outer join reduction, full joins and semi/anti joins in `EXPLAIN` are refused; a `SERIALIZABLE` remainder at larger tables is documented in [docs/compat/serializable.md](docs/compat/serializable.md).
* The SQL parser is PostgreSQL's own, compiled to WebAssembly and run in pure Java: no native code, so no JDK native-access warning and no platform list (any JDK 17+ platform; CI runs the build and unit tests on Linux x86-64 and arm64, macOS arm64 and Windows, see [docs/compat/ci-claims.md](docs/compat/ci-claims.md)). It costs about 0.1 s once per JVM and about 60 microseconds per distinct statement. An optional module, `lethe-parser-native`, runs the native library instead (`-Dlethe.parser=native`; macOS and Linux glibc).
* Kotlin users need Kotlin 2.2 or later to compile against the Lethe classes (Java users are not affected).
* Spring Boot 3.2 and later 3.x, and Boot 4.x, are tested (see [docs/compat/g2-report.md](docs/compat/g2-report.md)).
* Not a security boundary: side channels and resource limits are not modelled.

## Documentation

The documentation is also a website: **https://sunbeamforce.github.io/lethe/** (built from the files below, so it never differs from them).

* [Getting started](docs/guides/getting-started.md): from nothing to a passing test.
* [Recipes](docs/guides/recipes.md): Flyway, Liquibase, JPA and Hibernate, JdbcTemplate.
* [Using Lethe in tests](docs/guides/using-lethe-in-tests.md): the JUnit extension, the Spring starters, the parser.
* [Moving from H2 or Testcontainers](docs/guides/migrating.md), [Running a standalone server](docs/guides/standalone-server.md), [Troubleshooting](docs/guides/troubleshooting.md).
* [Compatibility and versioning](docs/guides/compatibility-and-versioning.md), [supported API](docs/api.md), [What Lethe is not](docs/guides/what-lethe-is-not.md).

## Getting help

* **Questions and bugs:** [issues](https://github.com/sunbeamforce/lethe/issues) are where bug reports and "different from PostgreSQL" reports belong (templates are provided). **While the project is new, creating issues and pull requests is temporarily limited to the maintainers** (a GitHub setting, until the contributor agreement has been reviewed); the limit will be lifted as soon as that is done, and this page will say so.
* **Security problems:** report privately, see [SECURITY.md](SECURITY.md); that route is open to everyone.

## Contributing

Contributions are welcome in principle; see [CONTRIBUTING.md](CONTRIBUTING.md) for the rules (behaviour from the PostgreSQL documentation and differential tests, never from server source; a differential case with every change). Outside pull requests are not accepted until the contributor agreement has been reviewed.

## Project documents

[docs/STATUS.md](docs/STATUS.md) (where things are) · [docs/ROADMAP.md](docs/ROADMAP.md) (the plan) · [docs/adr/](docs/adr/) (decisions) · [docs/compat/](docs/compat/) (evidence and known differences) · [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md).

## Licence

Apache-2.0, copyright Sunbeamforce Limited: [LICENSE](LICENSE), [NOTICE](NOTICE), [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md); decision in [ADR 0019](docs/adr/0019-licence-and-contribution-terms.md). Outside contributions are accepted under a contributor licence agreement ([CONTRIBUTING.md](CONTRIBUTING.md), [CLA.md](CLA.md), draft until reviewed by a lawyer). Security: [SECURITY.md](SECURITY.md). Name and trademarks: [TRADEMARK.md](TRADEMARK.md). Compatibility matrix: [docs/compat/matrix.md](docs/compat/matrix.md).
