# lethe-spring-boot-starter

**Spring Boot 3 starter.** Registers a Lethe database as the application's `DataSource` in tests and restores it after every test. For Spring Boot 3.2 and later 3.x.

Add it as a test dependency with the PostgreSQL driver; nothing else. Properties: `lethe.enabled`, `lethe.database`, `lethe.reset-between-tests`. See [Using Lethe in tests](../docs/guides/using-lethe-in-tests.md#spring-boot).

```xml
<dependency>
  <groupId>com.sunbeamforce</groupId>
  <artifactId>lethe-spring-boot-starter</artifactId>
  <version>0.1.0</version>
  <scope>test</scope>
</dependency>
```

Published. Part of [Lethe](https://github.com/sunbeamforce/lethe), a PostgreSQL-compatible database for tests on the JVM (Apache-2.0, experimental). Not affiliated with or endorsed by the PostgreSQL project.
