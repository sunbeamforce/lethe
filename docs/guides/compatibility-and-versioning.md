# Compatibility and versioning

## Versions Lethe supports

| What | Supported |
|---|---|
| JDK | 17 or later. CI runs the tests on 17, 21 and 25 (Linux x86-64 and arm64) and on 26 nightly. |
| PostgreSQL behaviour | 16 (default) and 17 (`-Dlethe.postgres.version=17`, one version per JVM). Checked against real servers 16.16 and 17.12. |
| Spring Boot | 3.2 and later 3.x (starter `lethe-spring-boot-starter`), and 4.x (`lethe-spring-boot4-starter`). Tested: 3.2.12, 3.5.16, 4.0.10, 4.1.3 and 4.2.0. |
| Platforms | The default parser is pure Java and runs wherever the JDK does. CI runs the test suite on Linux (x86-64, arm64), the unit tests on macOS arm64 and Windows. The optional native parser is built for Linux x86-64 and arm64 and macOS arm64 and x86-64. |
| Kotlin | Kotlin projects need Kotlin 2.2 or later to compile against Lethe's classes; Java is not affected. |

Every platform and JDK claim is backed by a green job: [What CI proves](../compat/ci-claims.md). What is not claimed is listed there too.

## Version numbers

Lethe is at `0.x` and **experimental**: while the major version is 0, any release may change anything, including the public API ([API](../api.md)); the [changelog](../../CHANGELOG.md) says what changed. From 1.0, the documented API is covered by semantic versioning and a binary-compatibility check in CI guards it.

## What is public

Only what [docs/api.md](../api.md) lists. Everything else, including the whole of `lethe-engine` and most of `lethe-sql`, is internal and may change in any release. System properties marked "debugging and tuning" in that page may disappear without notice.

## Reporting a difference

A test that passes on Lethe and fails on PostgreSQL is a bug. [Open an issue](https://github.com/sunbeamforce/lethe/issues). Security problems: [SECURITY.md](../../SECURITY.md).
