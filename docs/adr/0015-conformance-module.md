# 0015. A test-only `lethe-conformance` module

- Status: accepted
- Date: 2026-12-04
- Decides: where tests that compare the engine with the real Postgres oracle live (extends ADR 0013)

## Context
M1.2 onward needs tests that run the engine and the real Postgres 16 oracle side by side. The oracle candidates live in `lethe-bench` (Java 21); the library modules (`lethe-sql`, `lethe-engine`, `lethe-server`) target Java 17 and must not depend on bench code, and from M1.3 `lethe-bench` itself depends on `lethe-server` (the real-engine candidate), so an engine test depending on bench would be a cycle.

## Decision
New module `lethe-conformance` (Java 21, no production code) depends on `lethe-engine`, `lethe-bench` and `lethe-testkit` and holds the differential conformance tests: type codecs (M1.2), then SQL semantics through the server (M1.3 onward). Engine modules keep their own pure unit tests. Conformance tests start the oracle (zonky by default, `-Dlethe.oracle=<candidate id>` to choose another) and must never be skipped silently: if the oracle cannot start, the test fails.

## Consequences
Reactor order: testkit, sql, engine, server, bench, capture, conformance. the working plan m1-scope-cases (kept by the maintainers, not in this repository) cases that need only codecs are checked here first.
