# Recipes

Each recipe is a complete, working set-up. The Flyway recipe is compiled and run in CI against the staged release artifacts (`tools/consumer-smoke`); the Spring Boot recipes mirror the sample tests in `lethe-spring-boot-starter` and `lethe-spring-boot4-starter`, which run unchanged on Lethe and on a real PostgreSQL 16.

Not yet verified for 0.1.0, so not given as a recipe: jOOQ, Spring Batch, Spring Session JDBC and Quartz ([evidence and gaps](../compat/g2-report.md)). They may well work; we have not shown it.

## Flyway with JUnit 5

Add `org.flywaydb:flyway-core` and, for Flyway 10 and later, `org.flywaydb:flyway-database-postgresql` as test dependencies (Flyway ships each database as a separate module). Put migrations in `src/test/resources/db/migration` (or your main resources).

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

The migration runs once per test class; every test then starts from the migrated state and is restored afterwards.

## Flyway or Liquibase with Spring Boot

Add the starter (`lethe-spring-boot-starter`, or `lethe-spring-boot4-starter` for Spring Boot 4) and the PostgreSQL driver as test dependencies. Nothing else: the starter registers a Lethe server as the `DataSource`, so Boot's own Flyway or Liquibase auto-configuration migrates it when the context starts. The migrated state is what every test is restored to.

Liquibase: set `spring.liquibase.change-log` as usual. Liquibase 5.x is under the Functional Source License; Lethe's own tests use Liquibase 4.x, and both work.

## JPA and Hibernate with Spring Boot

`@DataJpaTest`, `@JdbcTest` and `@SpringBootTest` work without `@AutoConfigureTestDatabase`: the starter sets `spring.test.database.replace=none` as a default. Keep `spring.jpa.hibernate.ddl-auto=validate` (as the sample does) if migrations create the schema, so a mapping that does not match the real schema fails the test, as it would in production.

<!-- verified-by: lethe-spring-boot-starter/src/test/java/com/sunbeamforce/lethe/sample/BookRepository.java -->
```java
public interface BookRepository extends JpaRepository<Book, Long> {
    List<Book> findByPublishedAfterOrderByTitle(LocalDate date);
}
```

## JdbcTemplate and plain JDBC

Nothing special: the `DataSource` points at Lethe. Batches, generated keys, catalog queries (`pg_indexes`, `information_schema`) work; see the sample `JdbcSliceTest`.

## Tests that commit

With Spring, the database is restored after every test method, so tests need no `@Transactional` rollback to stay independent; tests that roll back cost nothing, tests that commit are restored in one step. Switch it off with `lethe.reset-between-tests=false`. Limits (schema changes inside a test, which behave in surprising ways; parallel tests): [Using Lethe in tests](using-lethe-in-tests.md#limits-worth-knowing).

## Running the same tests on real PostgreSQL

Lethe is for the fast inner loop. Run the same tests against a real PostgreSQL (Testcontainers or similar) in CI before release: `lethe.enabled=false` switches the starter off, so the same test code can use a normal datasource. See [What Lethe is not](what-lethe-is-not.md).
