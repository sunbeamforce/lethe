# Benchmark refresh for 0.1.0 (2026-12-09)

Same tool as the bake-off (`lethe-bench`, `BakeoffKt <candidate> cold|mem|ops`, fresh JVM per cold run), Apple silicon laptop, JDK 21, other work running on the machine, so read the numbers as orders of magnitude. The bake-off table of 2026-12-04 (`docs/compat/bakeoff-session1-2026-12-04.md`) remains the comparison with Testcontainers, zonky and pglite4j.

| | Lethe, WebAssembly parser (default) | Lethe, native parser | H2 in PostgreSQL mode |
|---|---|---|---|
| Cold start: JVM to first answered `select 1` (in-JVM total, 5 to 7 runs) | 241 to 269 ms (whole process 0.28 to 0.31 s) | 211 to 236 ms | 109 to 118 ms |
| Ratio to H2 | 2.2x | 1.9x | 1 |
| Heap with 0 / 10 / 50 migrated databases | 17 / 19 / 30 MB | not measured | 8 (10 dbs) / 15 (50 dbs) MB |
| Empty database plus first query | median 4.0 ms (p95 4.5) | | |
| Public schemas applied (61 statements) | median 6.9 ms | | |
| Migrated clone from a template plus first query | median 2.3 ms | | |
| Reset after a test that inserted 100 rows (rollback / truncate) | 0.05 ms / 0.56 ms | | |

* Criterion 2 of ADR 0003 (cold start within 3x of H2) still holds with the WebAssembly parser (2.2x). The parser accounts for about 100 ms of the first query (module load and instantiate); the native parser for about 40 ms.
* The first parsed statement of a JVM is the slow one; later distinct statements cost about 60 microseconds (native 36).
* The heap figure includes one parser instance (about 8 to 11 MB); every further concurrent parser instance adds about 8 MB, at most 4 by default (`-Dlethe.parser.pool`).
* Test-suite effect: the Hibernate ORM subset (about 3,500 tests) ran in 1 m 29 s against Lethe with the WebAssembly parser, 1 m 25 s with the native one, and 3 m 18 s against a real PostgreSQL started from the zonky binaries on the same machine.
