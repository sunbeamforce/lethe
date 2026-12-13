# Troubleshooting

## `No suitable driver found for jdbc:postgresql://127.0.0.1:...`

The PostgreSQL JDBC driver is not on the test classpath. Lethe does not bring one: add `org.postgresql:postgresql` as a test dependency ([Getting started](getting-started.md)).

## Flyway: `No Flyway database plugin found to handle jdbc:postgresql://...` (Flyway 10 and later)

Flyway ships each database as its own module. Add `org.flywaydb:flyway-database-postgresql` (same version as `flyway-core`) as a test dependency.

## `table ... was altered since the snapshot; take a new snapshot after changing the schema`

After every test the database is restored to the state it had when the first test started, and a test changed a table's definition (`ALTER TABLE`) together with some rows. That test fails, and so does every later test in the class, until the schema is marked again. Fix: create and change tables in your migrations, not inside tests. If a test must change the schema, call `lethe.markMigrated()` (plain JUnit) after the change so the new definition becomes the starting point.

The same cause can also show up without any error. The restore only runs after a test that changed data, so a test that creates or alters a table **without touching any row** leaves its change in place for the tests that follow (a table that a test creates and fills is dropped again). If tests depend on each other's leftovers, look here first.

## Tests interfere with each other, or the restore is refused

Tests that share one Spring context share one database and must not run in parallel: the restore needs a quiet database, and a transaction still open at that moment is refused. Run the tests of a context sequentially (JUnit's default). With plain JUnit every test class already has its own database.

## `-Dlethe.parser=native needs the module com.sunbeamforce:lethe-parser-native`

You chose the native parser without adding its module. Add `com.sunbeamforce:lethe-parser-native`, and on JDK 24 and later add `--enable-native-access=ALL-UNNAMED` to the test JVM arguments. Or remove the property: the default WebAssembly parser needs nothing. There is no silent fallback, by design.

## `0A000` / "not supported" errors

Lethe refuses what it cannot do correctly instead of guessing. Look the feature up in the [known gaps](../compat/known-gaps.md), in the [matrix](../compat/matrix.md) (section "Refused with a named error") and in [what Lethe is not](what-lethe-is-not.md). If it is missing and your tests need it, open an [issue](https://github.com/sunbeamforce/lethe/issues) with the statement.

## `EXPLAIN` is refused

`EXPLAIN` is exact for the plan shapes listed in [EXPLAIN](../compat/explain.md) and refused otherwise. For best-effort output instead, set `-Dlethe.explain=approximate`.

## Kotlin: the compiler complains about Lethe's classes

Kotlin projects need Kotlin 2.2 or later to compile against Lethe's classes. Java projects are not affected.

## Heap use of the SQL parser

The parser pool holds up to 4 parser instances by default (the CPU count, at most 4), about 8 MB of heap each. If heap is tight, lower it with `-Dlethe.parser.pool=N`.

## A test passes on Lethe and fails on PostgreSQL

That is a bug in Lethe, or a difference we should document. Please [open an issue](https://github.com/sunbeamforce/lethe/issues) with the statement and the PostgreSQL version.
