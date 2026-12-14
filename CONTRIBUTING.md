# Contributing to Lethe

> **Status:** the project is new and outside contributions are not accepted yet: the contributor agreement (`CLA.md`) is still a draft awaiting legal review, and creating issues and pull requests is temporarily limited to the maintainers. These rules are what contributors will be asked to follow when that opens.

Thank you for helping. Lethe is a PostgreSQL-compatible in-memory database for application tests; its value is that it behaves like PostgreSQL where tests can tell the difference, and says so loudly where it does not.

## Before you start
* **Open an issue first** for anything bigger than a small fix, so the approach can be agreed. The long-term plan is in `docs/ROADMAP.md`, the current state in `docs/STATUS.md`, decisions in `docs/adr/`.
* **Contributor License Agreement.** Contributions need a signed CLA (`CLA.md`: individual or entity). A bot asks for it on your first pull request. Lethe is open core: the CLA lets Sunbeamforce Limited keep offering the project under Apache-2.0 and also license it in other ways.
* Be kind: `CODE_OF_CONDUCT.md` applies.

## The rules that matter most
1. **Behaviour comes from the PostgreSQL documentation and from differential tests against a real server, never from PostgreSQL server source.** Do not paste or port server code, comments or error-message tables; write what the documentation and the oracle tell you. Mention where in the documentation you looked.
2. **No private or third-party application code, schemas or data** in the repository. Test material is synthetic, or a public schema script of a permissively licensed project with its licence stated (`lethe-bench/corpus/NOTICE`).
3. **Every behaviour change comes with a differential case** (`lethe-bench/corpus/synthetic/*.sql`, or a multi-session `.mscript` for concurrency) that runs on real PostgreSQL and on Lethe and must match, including SQLSTATE and, where relevant, column types. Unsupported features must fail loudly with a named error; silent differences are the worst kind of bug.
4. **Every source file carries the SPDX header** (`python3 tools/spdx.py --fix` adds it); `--check` runs in CI.
5. Commits are small and say why. A changed decision is a new ADR, never an edit of an old one.

## Build and test
* JDK 21 builds everything (library modules compile for Java 17); Maven 3.9; Docker only for rebuilding the WebAssembly modules or the Linux native libraries.
* `mvn -B verify -pl '!lethe-bench,!lethe-capture,!lethe-conformance'` runs the unit tests; no native library and no Docker needed.
* The differential suites need a real PostgreSQL started from the zonky binaries: `mvn -B test -pl lethe-testkit,lethe-sql,lethe-engine,lethe-server,lethe-bench,lethe-conformance -Dtest='com.sunbeamforce.lethe.*.*Test' -DargLine="-Dlethe.oracle=zonky-c"` (add `-Dzonky.binaries.version=17.12.0 -Dlethe.test.postgres.version=17` for PostgreSQL 17; the tests run as 16 otherwise). See `CLAUDE.md` for the details that save time (friend paths between modules, build order).
* The parser is PostgreSQL's own, compiled to WebAssembly: `tools/wasm/build-wasm.sh` (Docker) rebuilds the modules and `--check` verifies they are byte-identical to the committed ones. Do not edit them by hand.

## Pull requests
Describe what changes for a user, what you ran, and which differential cases cover it. Keep unrelated changes out. A maintainer may ask you to split a large change.

## Security
Report vulnerabilities privately (`SECURITY.md`), not in a public issue.
