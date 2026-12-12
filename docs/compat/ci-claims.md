# What CI proves (platforms, JDKs, parsers)

Every claim of platform or JDK support in this repository is backed by a green job of the `ci` workflow, or it is not claimed. Evidence: runs on the private repository on 2026-12-11 and 2026-12-12 (the repository was private when these ran); the nightly jobs and the newest-PostgreSQL-minor job run only on a public repository and have not run yet.

| Claim | Job | Result |
|---|---|---|
| Published modules build and pass their tests on JDK 17, 21 and 25 on Linux x86-64 | `build (ubuntu-24.04, 17 / 21 / 25)` | green, 2026-12-12 |
| The same on Linux arm64 | `build (ubuntu-24.04-arm, 17 / 21 / 25)` | green, 2026-12-12 |
| JDK 26 | `jdk-next` | green, 2026-12-12 (manual run; nightly once public) |
| The default WebAssembly parser works on macOS arm64 (build, unit tests of the SQL, engine, server and JUnit modules) | `smoke (macos-15)` | green, 2026-12-12 |
| The same on Windows | `smoke (windows-2025)` | green, 2026-12-12 |
| The optional native parser builds and passes its smoke test (both PostgreSQL majors, loaded in one JVM, agreeing with the WebAssembly parser on trees, errors and PL/pgSQL) on Linux x86-64, Linux arm64, macOS arm64 and macOS x86-64 | `native (...)` four jobs | green, 2026-12-12 |
| Differential tests against real PostgreSQL 16.16 and 17.12 (127 synthetic cases, 217 multi-session scripts, 296 lock scenarios, public scripts, metadata) | `differential (16, 16.16.0)`, `differential (17, 17.12.0)` | green, 2026-12-12 |
| Release artifacts: SPDX headers, licence report, reproducible WebAssembly modules, staged bundle, Maven and Gradle consumers (also with another Chicory version on the class path), upload rehearsal against a mock Portal | `release-checks` | green, 2026-12-12 |

**Not claimed:** JDKs other than 17, 21, 25 and 26; Linux musl (Alpine) and Windows for the native parser (the WebAssembly parser is the default there); macOS on Intel for the WebAssembly parser (only the native library is built there; the pure-Java parser has no Intel-specific code, but no job runs the test suite on Intel macOS); GraalVM native-image; Windows and macOS differential tests against a real PostgreSQL (the differential jobs run on Linux x86-64 only).
