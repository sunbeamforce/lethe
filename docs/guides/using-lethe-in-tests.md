# Using Lethe in tests

Lethe is a PostgreSQL-compatible database that lives in your test JVM: no Docker, no downloaded binaries. Your code talks to it through the normal PostgreSQL JDBC driver. It is experimental (version 0.1.0). New here? Start with [Getting started](getting-started.md); this page is the reference for the JUnit extension, the Spring starter and the parser.

## Spring Boot

Put the starter on the **test** classpath and nothing else changes:

```xml
<dependency>
  <groupId>com.sunbeamforce</groupId>
  <artifactId>lethe-spring-boot-starter</artifactId>   <!-- lethe-spring-boot4-starter for Spring Boot 4 -->
  <version>0.1.0</version>
  <scope>test</scope>
</dependency>
<dependency>
  <groupId>org.postgresql</groupId>
  <artifactId>postgresql</artifactId>
  <scope>test</scope>
</dependency>
```

* The starter starts a Lethe server with the application context and registers it as the `DataSource` (through Spring Boot's `JdbcConnectionDetails`), so Flyway, Liquibase, JPA and `JdbcTemplate` use it.
* `@DataJpaTest`, `@JdbcTest` and `@SpringBootTest` work without `@AutoConfigureTestDatabase`: the starter sets `spring.test.database.replace=none` as a default.
* After every test method the database goes back to the state it had when the first test of the context started (the migrated state). Tests that roll back cost nothing; tests that commit are restored in one step, through the same pooled connections. Switch it off with `lethe.reset-between-tests=false`.
* `lethe.enabled=false` switches the starter off (to run the same tests against another database); `lethe.database` names the database.
* Supported and tested: Spring Boot 3.2.12 (Hibernate 6.4, Flyway 9), 3.5.16 (Hibernate 6.6, Flyway 11), 4.0.10, 4.1.3 and 4.2.0 (Hibernate 7, Flyway 12); the sample tests in both starter modules run unchanged on Lethe and on PostgreSQL 16 (`-DargLine=-Dsample.realpg=true`). With Boot 3.4 and later (Flyway 10 and later) add `org.flywaydb:flyway-database-postgresql` to your test dependencies: Flyway ships each database as a separate module. Liquibase 5.x is under the Functional Source License; Lethe's own tests use Liquibase 4.x, and both work.

## JUnit 5 without Spring

```java
@LetheTest
class OrderTest {
    @BeforeAll static void migrate(Lethe lethe) throws Exception { /* run Flyway or SQL against lethe.jdbcUrl() */ }
    @Test void saves(Lethe lethe) throws Exception { try (Connection c = lethe.connection()) { /* ... */ } }
}
```

Each test class gets its own server; after every test the data is restored to what it was at the start of the first test.

## Test classes in parallel

With the JUnit extension every test class has its own server and its own database, so test classes can run at the same time, even with tables of the same name. Switch it on in `src/test/resources/junit-platform.properties`; the release checks run this configuration with two classes that wait for each other, so they must really overlap:

<!-- verified-by: tools/consumer-smoke/maven/src/test/resources/junit-platform.properties -->
```
junit.jupiter.execution.parallel.enabled=true
junit.jupiter.execution.parallel.mode.classes.default=concurrent
```

Tests inside one class (and tests that share one Spring context) must not run in parallel: they share a database, and the restore after each test needs it quiet.

## Copying a database

Besides the default database `lethe`, a server can hold more. `CREATE DATABASE ... TEMPLATE` makes an independent copy of an existing database, rows included, in milliseconds for a small database. Use it when a test needs its own copy of a migrated database, or two databases at once. Connect to the copy with the same URL and the new name:

<!-- verified-by: tools/consumer-smoke/maven/src/test/java/smoke/CloneRecipeTest.java -->
```java
s.execute("create database copy1 template lethe");
String copyUrl = lethe.jdbcUrl().replaceAll("/lethe$", "/copy1");
try (Connection c = DriverManager.getConnection(copyUrl, lethe.username(), lethe.password()); Statement s = c.createStatement()) {
    s.execute("insert into t values (2, 'b')");
}
```

Changes in the copy do not touch the original and the other way round. A connection to a database name that does not exist creates an empty one.

## The parser and the JVM

Lethe parses SQL with PostgreSQL's own parser compiled to WebAssembly and run inside the JVM: nothing to install, no native library, no JDK warning on JDK 24 and later. The first statement in a JVM pays about 0.1 s to load it. Choose PostgreSQL 17 with `-Dlethe.postgres.version=17` (default 16). If you prefer the native parser (about 40 ms to load, a little faster per statement), add `lethe-parser-native` and `-Dlethe.parser=native`; on JDK 24 and later add `--enable-native-access=ALL-UNNAMED` to the test JVM arguments or the JDK prints a warning (and a later JDK may refuse). Kotlin projects need Kotlin 2.2 or later to compile against Lethe's classes.

**No dependency clashes.** The WebAssembly runtime the parser needs (Chicory) is embedded in the `lethe-sql` jar under a private package name, so another Chicory version in your build cannot conflict with it. (Stack traces from inside the parser show `com.sunbeamforce.lethe.sql.internal.chicory`.)

## Limits worth knowing

* The restore puts rows and sequences back, and it runs after a test only if that test changed data. Create tables and change their definitions in your migrations, not inside tests. What happens otherwise (measured on 0.1.0): a table a test creates is dropped by the restore if the test also changed rows, but stays for later tests if it changed none; a test that alters a table and changes rows fails with `table ... was altered since the snapshot; take a new snapshot after changing the schema`, and so does every later test until the schema is marked again (`lethe.markMigrated()` in plain JUnit); a schema-only change (no rows touched) is not restored and is silently kept.
* Tests of one context must not run in parallel (the reset needs a quiet database); a transaction still open at reset time is refused. Test classes can: see above.
* Privileges, `pg_hba`, replication, extensions beyond the allow-list and PL languages other than PL/pgSQL are not available: see `docs/compat/` for the matrix.
