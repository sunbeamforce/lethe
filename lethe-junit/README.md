# lethe-junit

**JUnit 5 extension.** Gives every test class its own in-memory PostgreSQL-compatible database and restores it to its migrated state after every test.

`@LetheTest` on the class and a `Lethe` parameter in tests; see [Getting started](../docs/guides/getting-started.md) and [Recipes](../docs/guides/recipes.md).

<!-- verified-by: tools/consumer-smoke/maven/pom.xml -->
```xml
<dependency>
  <groupId>com.sunbeamforce</groupId>
  <artifactId>lethe-junit</artifactId>
  <version>0.2.0</version>
  <scope>test</scope>
</dependency>
```

Also add the PostgreSQL JDBC driver (`org.postgresql:postgresql`) as a test dependency: it is not pulled in for you.

Published. Part of [Lethe](https://github.com/sunbeamforce/lethe), a PostgreSQL-compatible database for tests on the JVM (Apache-2.0, experimental). Not affiliated with or endorsed by the PostgreSQL project.
