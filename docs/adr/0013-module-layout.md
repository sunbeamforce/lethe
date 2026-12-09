# 0013. Module layout for M1

- Status: accepted
- Date: 2026-12-04
- Decides: M1.0 housekeeping (working plan M1-core-engine (not in this repository))

## Decision
| Module | Java target | Purpose | Depends on |
|---|---|---|---|
| `lethe-sql` | 17 | parser binding (libpg_query via JNA, ADR 0006), AST, analyzer | none |
| `lethe-engine` | 17 | catalog, types, MVCC storage, executor | `lethe-sql` |
| `lethe-server` | 17 | pgwire server, embeddable `LetheServer` | `lethe-engine` |
| `lethe-testkit` | 21 | differential harness (exists) | none |
| `lethe-bench` | 21 | candidates, bake-off runners, corpus, benchmark tests (exists) | `lethe-testkit` |
| `lethe-capture` | 21 | real-client scenarios (exists) | `lethe-bench` |
Library modules are built by JDK 21 with `--release 17` and Kotlin `-Xjdk-release=17` so no Java 18+ API can leak in (ADR 0010: Java 17 minimum). Bench-side modules may use Java 21. The engine modules never depend on bench-side modules; bench-side modules gain a `lethe-server` dependency in M1.3 for the real-engine candidate. Spikes stay standalone under `lethe-bench/spikes/`. Package roots: `dev.lethe.sql`, `dev.lethe.engine`, `dev.lethe.server` (placeholder group id `dev.lethe`, to be replaced before publishing; ADR 0011).

## Consequences
`mvn -o test-compile` builds all modules; a JDK 17 is not installed locally (JDK 21 with `--release` is the build), so CI on real JDK 17 is the confirmation once a remote exists.
