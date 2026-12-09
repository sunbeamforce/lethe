# M1.1: parser binding results, 2026-12-04

Code: `lethe-sql` (JNA binding to libpg_query 16-5.2.0, `Json` reader, `NativeLibraries` cache), `tools/build-native.sh`. Decision: ADR 0014.

## Exit criteria (working plan M1-core-engine (not in this repository), M1.1)
| Criterion | Result |
|---|---|
| 344 of 344 valid corpus statements parse | **yes** (`PgQueryTest`, macOS arm64 JDK 21; `SmokeMain` on Linux arm64, JDK 17.0.21) |
| 12 of 12 invalid statements rejected with Postgres's message and position | **yes**: every message starts with `syntax error`, cursor positions are reported; `select from from t` gives `syntax error at or near "from"` at position 13 |
| AST ADR | **ADR 0014** (JSON tree, own typed AST; protobuf rejected on cold-start cost) |
| JNA by-value struct return proven on macOS arm64 and Linux | **yes**: macOS arm64 (tests) and Linux aarch64 (Docker, real JDK 17); Linux x86-64 library built in the background, run under emulation pending |
| libpg_query thread-safety proven (16 parallel threads, identical results) | **yes** on both platforms above |
| native libraries built by a local script | **yes**: `tools/build-native.sh` (macOS 7 s; Linux arm64 through Docker; x86-64 under emulation) |
| Third-party notices | `THIRD-PARTY-NOTICES.md` draft (M1.0); proto copy removed again |

## Tests (`lethe-sql`, 8 tests plus the Linux smoke main)
Corpus parse and rejection, tree shape (`InsertStmt` with `onConflictClause` and `returningList`), error position, 16-thread determinism, Unicode (Bengali and accented text round-trip), JSON reader on all value kinds, malformed input and every corpus tree.

## Cold start in a fresh JVM (macOS arm64, JDK 21)
native load 44 ms, first parse with JSON tree 15 ms, second parse 0.17 ms; first run on a machine 329 ms (one-time unpack). Linux arm64 container (JDK 17): 113 ms load, 16 ms first parse after the unpack run (file-system mount makes loading slower there).

## JSON reader (measured, `JsonBenchMain`)
First call in a fresh JVM 1-3 ms; steady state about 3 microseconds per statement (344 trees, average 738 characters). Jackson's first `ObjectMapper` plus `readTree`: 144-182 ms in a fresh JVM. (An earlier draft of the code comment claimed 10 microseconds and 50-100 ms; neither had been measured.)

## Notes and surprises
- The Kotlin plugin's `sourceDirs` setting at plugin level overrode the test sources too (only the main sources were compiled into the test output and no tests ran, with a green build): caught because the surefire output listed no tests. Fixed in the spike pom and gone with protobuf.
- protoc 4.x ignores `optimize_for = LITE_RUNTIME` for Java; lite generation needs `--java_out=lite:` (the ascopes plugin's `liteOnly`). A proto enum value named `VALUES` collides with a generated static field and had to be renamed.
- Not yet done in M1.1: the Linux x86-64 run (library build still running under emulation at the time of writing) and the musl build (M8).
