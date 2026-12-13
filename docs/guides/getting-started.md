# Getting started

This page takes you from nothing to a passing test in about five minutes. You need JDK 17 or later and a build with JUnit 5. No Docker, no installed PostgreSQL.

## 1. Add the dependencies

Lethe and the PostgreSQL JDBC driver, both as test dependencies. Lethe does not pull the driver in for you: it is reached through the normal driver, so use the one your application uses.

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

Gradle:

```kotlin
testImplementation("com.sunbeamforce:lethe-junit:0.1.0")
testImplementation("org.postgresql:postgresql:42.7.7")
```

If you add more than one Lethe module, import the `com.sunbeamforce:lethe-bom` bill of materials so they stay on one version. Spring Boot projects: use [the starter](using-lethe-in-tests.md#spring-boot) instead of `lethe-junit`.

## 2. Write a test

<!-- verified-by: tools/consumer-smoke/maven/src/test/java/smoke/LetheSmokeTest.java -->
```java
@LetheTest
class LetheSmokeTest {
    @Test
    void parsesAndRunsPostgresSql(Lethe lethe) throws Exception {
        try (Connection c = lethe.connection(); Statement s = c.createStatement()) {
            s.execute("create table t (id serial primary key, v jsonb not null, ts timestamptz default now())");
            s.execute("insert into t (v) values ('{\"a\": [1,2,3]}') on conflict do nothing");
            try (ResultSet r = s.executeQuery("select v -> 'a' ->> 1 as second, version() like 'PostgreSQL 16%' as pg from t")) {
                r.next();
                assertEquals("2", r.getString("second"));
                assertEquals(true, r.getBoolean("pg"));
            }
        }
    }
}
```

`@LetheTest` gives the test class its own in-memory server on a free loopback port. The `Lethe` parameter gives you `jdbcUrl()`, `username()`, `password()` and `connection()`. Everything else is plain JDBC: you can hand `jdbcUrl()` to Flyway, Liquibase, Hibernate, a connection pool or any tool that speaks PostgreSQL.

## 3. Run it

`mvn test` (or `gradle test`). The first statement in the JVM takes about 0.1 s longer, because the SQL parser, which is PostgreSQL's own compiled to WebAssembly, loads then.

## What happens between tests

After every test method, the data goes back to what it was when the first test of the class started. So a test that inserts, updates or deletes cannot disturb the next one. If you create the schema in a `@BeforeAll` (the usual place for migrations), the "start" state includes it. Details and limits: [Using Lethe in tests](using-lethe-in-tests.md).

## Next

* Run your migrations: [Recipes](recipes.md) (Flyway, Liquibase, JPA and Hibernate, JdbcTemplate).
* Coming from H2 or Testcontainers: [Moving from H2 or Testcontainers](migrating.md).
* Something failed: [Troubleshooting](troubleshooting.md).
* What Lethe is not: [What Lethe is not](what-lethe-is-not.md). Read it before relying on it.
