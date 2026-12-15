# Compatibility and versioning

## Versions Lethe supports

| What | Supported |
|---|---|
| JDK | 17 or later. CI runs the tests on 17, 21 and 25 (Linux x86-64 and arm64) and on 26 nightly. |
| PostgreSQL behaviour | 16, 17, 18 and 19; 19 is the default. Checked against real servers 16.16, 17.12, 18.7 and 19.0 (see below for how to choose). |
| Spring Boot | 3.2 and later 3.x (starter `lethe-spring-boot-starter`), and 4.x (`lethe-spring-boot4-starter`). Tested: 3.2.12, 3.5.16, 4.0.10, 4.1.3 and 4.2.0. |
| Platforms | The default parser is pure Java and runs wherever the JDK does. CI runs the test suite on Linux (x86-64, arm64), the unit tests on macOS arm64 and Windows. The optional native parser is built for Linux x86-64 and arm64 and macOS arm64 and x86-64. |
| Kotlin | Kotlin projects need Kotlin 2.2 or later to compile against Lethe's classes; Java is not affected. |

Every platform and JDK claim is backed by a green job: [What CI proves](../compat/ci-claims.md). What is not claimed is listed there too.

## Choosing the PostgreSQL version

Lethe behaves like one PostgreSQL major at a time, the *profile*. The profile decides the `server_version` it reports, the catalogs it shows, which functions and syntax exist and how errors read. Choose it in either way (one version per JVM; every test on the class path shares it):

1. **Add a profile artifact** to the test scope: `lethe-profile-pg16`, `lethe-profile-pg17`, `lethe-profile-pg18` or `lethe-profile-pg19` (group `com.sunbeamforce`, same version as the other Lethe artifacts; the bill of materials lists them). It contains no code, only a declaration of the major. Two different profile artifacts on one class path are an error that names both.
2. **Set the system property** `-Dlethe.postgres.version=17`. It wins over a profile artifact.

With neither, the default is **19**. If production runs PostgreSQL 16 and you used 0.1.0 (which defaulted to 16), add `lethe-profile-pg16` when you upgrade. [ADR 0025](../adr/0025-default-profile-and-how-a-version-is-selected.md) records the decision and [ADR 0024](../adr/0024-supported-postgresql-versions.md) the support policy.

## Text ordering (collation)

Text `ORDER BY`, comparison, `min`/`max` and text indexes follow an `en_US`-like ordering by default, which is what a PostgreSQL server installed with a typical operating system locale does. To get byte order (the `C` collation) for the whole database use `-Dlethe.collation=C`; `COLLATE "C"` on a column or an expression always gives it. 0.1.0 used byte order, so a 0.2 upgrade can change the order of mixed-case or accented text; [ADR 0023](../adr/0023-default-collation-is-en-us-like.md) has the reasoning.

## Version numbers

Lethe is at `0.x` and **experimental**: while the major version is 0, any release may change anything, including the public API ([API](../api.md)); the [changelog](../../CHANGELOG.md) says what changed. From 1.0, the documented API is covered by semantic versioning and a binary-compatibility check in CI guards it.

## What is public

Only what [docs/api.md](../api.md) lists. Everything else, including the whole of `lethe-engine` and most of `lethe-sql`, is internal and may change in any release. System properties marked "debugging and tuning" in that page may disappear without notice.

## Reporting a difference

A test that passes on Lethe and fails on PostgreSQL is a bug. [Open an issue](https://github.com/sunbeamforce/lethe/issues). Security problems: [SECURITY.md](../../SECURITY.md).
