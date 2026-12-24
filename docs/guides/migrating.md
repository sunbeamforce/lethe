# Moving from H2 or Testcontainers

Lethe replaces the database in your tests, not the one in production. People move for the same two reasons: H2 in PostgreSQL mode hides differences (partial indexes, locking, `DO` blocks, `information_schema`, `jsonb`), and a PostgreSQL container needs Docker and seconds to start. This page is a step-by-step guide for both starting points. Every code snippet in it comes from a Spring Boot project that is compiled and run against the released artifacts (`tools/consumer-smoke/spring-migration`), and the H2 comparison table is asserted by a test there, so it cannot drift from the facts.

## Pick a strategy

| Strategy | Use it when |
|---|---|
| **Replace H2 with Lethe** | Your tests run on H2 today. You get the real PostgreSQL schema, migrations and SQL in tests. |
| **Replace Testcontainers with Lethe** | Your tests start a PostgreSQL container on every run and you want them faster and Docker-free. |
| **Lethe for most runs, a real PostgreSQL for some** (recommended) | You want both: fast runs on every change, and the same tests on a real server before a release or nightly. [One profile does it](#keep-a-real-postgresql-run). |

Lethe behaves like PostgreSQL 16, 17, 18 and 19 where the differential suites can tell the difference, but it is not PostgreSQL ([What Lethe is not](what-lethe-is-not.md)). Keeping one real run is cheap insurance.

## Before you start

1. **Baseline.** Run your tests once against a real PostgreSQL (your current Testcontainers set-up, or a local server) so you know which failures are yours. A test that fails on real PostgreSQL will fail on Lethe too.
2. **Find the test-only database set-up.** Typical leftovers: an H2 URL with `MODE=PostgreSQL`, a dialect setting, `ddl-auto=create-drop`, `schema-h2.sql` or `data-h2.sql`, a Testcontainers configuration class, a `@Container` field.
3. **Check what the tests depend on.** Extensions outside the allow-list (PostGIS, pgvector, TimescaleDB), replication, or several processes sharing one database stay on a real server ([What Lethe is not](what-lethe-is-not.md)).
4. **Note the PostgreSQL version production runs.** Lethe supports 16, 17, 18 and 19 (default 19): add the matching `lethe-profile-pgNN` artifact or pass `-Dlethe.postgres.version=NN` ([how to choose](compatibility-and-versioning.md)).

## From H2 with Spring Boot

**1. Swap the dependencies.** Remove `com.h2database:h2`. Add the Lethe starter (`lethe-spring-boot4-starter` for Spring Boot 4) and the PostgreSQL driver. The starter registers a Lethe database as the application's `DataSource`.

<!-- verified-by: tools/consumer-smoke/spring-migration/pom.xml -->
```xml
<dependency>
  <groupId>com.sunbeamforce</groupId>
  <artifactId>lethe-spring-boot-starter</artifactId>
  <version>0.2.0</version>
  <scope>test</scope>
</dependency>
<dependency>
  <groupId>org.postgresql</groupId>
  <artifactId>postgresql</artifactId>
</dependency>
```

Gradle: `testImplementation("com.sunbeamforce:lethe-spring-boot-starter:0.2.0")` and `testImplementation("org.postgresql:postgresql")`; delete `testImplementation("com.h2database:h2")`.

**2. Delete the test datasource configuration.** Typical lines to remove from `application-test.properties` (or the test resources):

```properties
spring.datasource.url=jdbc:h2:mem:test;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE
spring.datasource.driver-class-name=org.h2.Driver
spring.jpa.database-platform=org.hibernate.dialect.H2Dialect
spring.jpa.hibernate.ddl-auto=create-drop
```

Hibernate picks the PostgreSQL dialect from the connection, so no dialect setting is needed. Let your real migrations build the schema and make Hibernate check it:

<!-- verified-by: tools/consumer-smoke/spring-migration/src/main/resources/application.properties -->
```properties
spring.jpa.hibernate.ddl-auto=validate
```

**3. Run the real migrations.** Flyway or Liquibase now run against Lethe exactly as against production, so delete H2-specific variants of your migrations or test schema scripts. A migration that H2 could not run, such as this partial index, works as it is:

<!-- verified-by: tools/consumer-smoke/spring-migration/src/main/resources/db/migration/V1__orders.sql -->
```sql
create table orders (
    id bigserial primary key,
    customer text not null,
    total numeric(10, 2) not null default 0
);
create index orders_open on orders (customer) where total > 0;
```

(With Flyway 10 or later also add `org.flywaydb:flyway-database-postgresql`, as for production.)

**4. Run the tests and fix what H2 had hidden.** The test classes themselves do not change. `@DataJpaTest`, `@JdbcTest` and `@SpringBootTest` work without `@AutoConfigureTestDatabase`:

<!-- verified-by: tools/consumer-smoke/spring-migration/src/test/java/demo/OrderRepositoryTest.java -->
```java
@DataJpaTest
class OrderRepositoryTest {
    @Autowired OrderRepository repo;
    @Test void seesTheMigratedSeedRow() { assertEquals(1, repo.findByCustomerOrderByIdDesc("seed").size()); }
}
```

After every test the database goes back to its migrated state, so tests need no cleanup code ([Using Lethe in tests](using-lethe-in-tests.md#spring-boot)).

### What changes when you leave H2

The same statements, run on H2 2.3.232 in PostgreSQL mode (the version Spring Boot 3.5 manages) and on Lethe. Where Lethe gives an error it is PostgreSQL's SQLSTATE; H2 reports its own codes, so tests that assert on H2 error codes or messages need updating.

| Statement | H2 (PostgreSQL mode) | Lethe | What to use |
|---|---|---|---|
| `id int auto_increment` | error | error `42601` | `bigserial`, or `generated always as identity` |
| `select top 1 ...` | error | error `42601` | `limit 1` |
| `create alias f for "..."` | accepted | error `42601` | `create function ... language plpgsql` |
| `merge into t key(id) values (1)` | accepted | error `42601` | `insert ... on conflict (id) do update`, or standard `MERGE ... USING` |
| column type `datetime` | accepted | error `42704` | `timestamp` or `timestamptz` |
| column type `double` | accepted | error `42704` | `double precision` |
| column type `clob` | accepted | error `42704` | `text` |
| column type `blob`, `tinyint` | error | error `42704` | `bytea`, `smallint` |
| `create index ... where c is not null` (partial index) | error | accepted | keep it: it is what production has |
| `where flag = 1` on a boolean | error | error `42883` | `where flag` or `= true` |
| table created as `Mixed`, found in `information_schema` as `mixed` | not found (names are stored upper case) | found | use lower case names |

The statements in the table are the ones measured; it is not a complete list. What Lethe supports is in the [compatibility matrix](../compat/matrix.md), what it refuses is in the same matrix (section "Refused with a named error"), the features known to differ are in the [known gaps](../compat/known-gaps.md), and the limits are in [what Lethe is not](what-lethe-is-not.md).

## From H2 without Spring

Before, a plain JDBC test on H2:

```java
try (Connection c = DriverManager.getConnection("jdbc:h2:mem:test;MODE=PostgreSQL")) { /* ... */ }
```

After: `@LetheTest` on the class and a `Lethe` parameter. The dependencies are [in Getting started](getting-started.md).

<!-- verified-by: tools/consumer-smoke/spring-migration/src/test/java/demo/LethePlainTest.java -->
```java
@LetheTest
class LethePlainTest {
    @Test void sameTestOnLethe(Lethe lethe) throws Exception {
        try (Connection c = lethe.connection(); Statement s = c.createStatement()) {
            s.execute("create table t (id int primary key)"); s.execute("insert into t values (1)");
        }
    }
}
```

## From Testcontainers with Spring Boot

Before, the test class starts a container and hands its connection details to Spring:

```java
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
class OrderRepositoryTest {
    @Container @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");
    // ...
}
```

To replace it: add the starter and the driver (as above), then delete the container field, `@Container`, `@ServiceConnection`, `@Testcontainers` and `@AutoConfigureTestDatabase`. The test class becomes the one in step 4 above. Remove `spring-boot-testcontainers`, `org.testcontainers:postgresql` and `org.testcontainers:junit-jupiter` from the dependencies (or keep them for the real run below). Docker is no longer needed to run the tests.

## Keep a real PostgreSQL run

This keeps Testcontainers for a second, slower run of the same tests, without duplicating any test code. The container becomes a configuration class that only exists in the `real` profile:

<!-- verified-by: tools/consumer-smoke/spring-migration/src/test/java/demo/RealPostgres.java -->
```java
@TestConfiguration(proxyBeanMethods = false)
@Profile("real")
class RealPostgres {
    @Bean @ServiceConnection PostgreSQLContainer<?> postgres() { return new PostgreSQLContainer<>("postgres:16"); }
}
```

The profile also switches Lethe off and tells Spring to use the container's datasource (`src/test/resources/application-real.properties`):

<!-- verified-by: tools/consumer-smoke/spring-migration/src/test/resources/application-real.properties -->
```properties
lethe.enabled=false
spring.test.database.replace=none
```

Import the configuration into the test (`@Import(RealPostgres.class)`; it does nothing without the profile). Then:

* **Normal run (Lethe):** `mvn test` or `./gradlew test`. No Docker.
* **Real run:** `SPRING_PROFILES_ACTIVE=real mvn test` (or `... ./gradlew test`). The same tests now run against a PostgreSQL container, and Flyway reports the real server version. Spring reads the environment variable, so this works the same with Maven and Gradle.

In CI, run the Lethe suite on every pull request and the `real` profile in a separate job that has Docker, nightly or before a release:

```yaml
jobs:
  tests:                      # fast, every pull request
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      - uses: actions/setup-java@v4
        with: { distribution: temurin, java-version: '21' }
      - run: mvn -B test
  real-postgres:              # same tests, real server, nightly or before release
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      - uses: actions/setup-java@v4
        with: { distribution: temurin, java-version: '21' }
      - run: mvn -B test
        env: { SPRING_PROFILES_ACTIVE: real }
```

If a test passes on Lethe and fails in the `real` run, that is a difference we want to know about: [open an issue](https://github.com/sunbeamforce/lethe/issues) with the statement.

## From Testcontainers without Spring

Before, a JUnit 5 test with a container:

<!-- verified-by: tools/consumer-smoke/spring-migration/src/test/java/demo/TestcontainersPlainTest.java -->
```java
@Testcontainers
class TestcontainersPlainTest {
    @Container static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");
    @Test void worksOnARealServer() throws Exception {
        try (Connection c = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword()); Statement s = c.createStatement()) {
            s.execute("create table t (id int primary key)"); s.execute("insert into t values (1)");
        }
    }
}
```

After: the `LethePlainTest` above. `@Container` and the container fields go; `postgres.getJdbcUrl()` and friends become `lethe.jdbcUrl()`, `lethe.username()`, `lethe.password()`, or simply `lethe.connection()`. Each test class gets its own database, restored after every test, and test classes can run in parallel ([Using Lethe in tests](using-lethe-in-tests.md#test-classes-in-parallel)).

## After you have moved

* **Delete what is no longer used:** the H2 or Testcontainers dependencies, `schema-h2.sql`, dialect and datasource overrides, test-only migrations.
* **Check test isolation.** If tests used `@Transactional` rollback or `@DirtiesContext` only to keep the database clean, they may not need to now. Beware the opposite: a test that changes the schema inside the test behaves in surprising ways ([Troubleshooting](troubleshooting.md)).
* **Expect a first run with some red.** Failures that name a feature are Lethe refusing something it cannot do correctly (SQLSTATE `0A000`); look them up in the [matrix](../compat/matrix.md) (section "Refused with a named error"), and if your tests need it, tell us.
* **Start-up.** No container and no download. The first statement in a JVM loads the SQL parser (about 0.1 s); after that statements are in-process.
