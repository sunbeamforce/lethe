# Moving from H2 or Testcontainers

Lethe is meant to replace the test database, not production. The usual reasons to move are the same two: H2 in PostgreSQL mode hides differences (partial indexes, locking, `DO` blocks, `information_schema`, `jsonb`), and a PostgreSQL container needs Docker and seconds to start.

## From H2 (`MODE=PostgreSQL`)

1. Remove the H2 dependency and the `jdbc:h2:mem:...;MODE=PostgreSQL` URL.
2. Add Lethe and the PostgreSQL driver as test dependencies ([Getting started](getting-started.md)); with Spring Boot, the starter replaces the datasource for you.
3. Run your migrations against it. Expect some tests to fail once: they were passing only because H2 accepted something PostgreSQL does not. That is the point. Fix the SQL or the migration, not the test.
4. Remove H2-only workarounds (`CREATE ALIAS`, dialect overrides, `ddl-auto=create` standing in for real migrations).

## From Testcontainers (or any PostgreSQL in Docker)

1. Replace the container (`PostgreSQLContainer`, `@ServiceConnection`, the JDBC URL from the container) with `@LetheTest` or the starter.
2. Keep one run against real PostgreSQL. Lethe is verified against PostgreSQL 16.16 and 17.12 but it is not PostgreSQL ([What Lethe is not](what-lethe-is-not.md)). The suggested set-up: Lethe for the fast inner loop and for most CI runs, and the same tests on a real server before release. With Spring, `lethe.enabled=false` switches the starter off so the same test code can use a normal datasource.
3. Tests that rely on extensions (PostGIS, pgvector and others outside the allow-list), replication, or several processes sharing one database stay on the real server.

## What you may notice

* **Failures that name a feature.** Where Lethe cannot match PostgreSQL it fails with a named error (SQLSTATE `0A000`), it does not answer differently. The list of what is not done yet is in the [gap catalogue](../compat/gap-catalogue.md); the supported surface is in the [matrix](../compat/matrix.md).
* **Different from PostgreSQL.** If a test passes on Lethe and fails on PostgreSQL, that is a bug: please [report it](https://github.com/sunbeamforce/lethe/issues).
* **Start-up.** No container and no download. The first statement in a JVM loads the SQL parser (about 0.1 s); after that statements are in-process.
