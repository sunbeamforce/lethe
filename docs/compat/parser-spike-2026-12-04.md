# Parser spike (M0 WP6), 2026-12-04

Candidates: **libpg_query** 16-5.2.0 (the real PostgreSQL 16 parser as a C library, BSD-3-Clause), the **ANTLR4 PostgreSQL grammar** from antlr/grammars-v4 `sql/postgresql` (MIT, commit `87a918f`, ANTLR 4.13.2) and **JSqlParser** 5.4 (hand-written, pure JVM). libpg_query was built locally with `make` (clang, arm64, 16 s) and called through the JDK 22 native-call API with a thin wrapper of our own; no published Maven binding exists. Spike code: `lethe-bench/spikes/parser/` (standalone, JDK 22, throwaway; generated ANTLR sources are not tracked). Raw output: `raw/parser-spike-*`.

Oracle: real Postgres 16 (statements classified valid unless SQLSTATE 42601). libpg_query is itself the ground truth for the large stress test.

## 1. Our corpus: 356 statements (344 valid, 12 deliberately invalid)
| Parser | Valid accepted | Invalid rejected | Time for all 356 (after warm-up) |
|---|---|---|---|
| libpg_query | 344 / 344 | 12 / 12 | 11 ms |
| ANTLR grammar | 344 / 344 | 12 / 12 | 254 ms (median 0.21 ms per statement, p95 3.1 ms) |
| JSqlParser | 338 / 344 (98.3%) | 10 / 12 | 187 ms |
JSqlParser misses `BEGIN` (and `BEGIN ISOLATION LEVEL`), `DO $$ ... $$` and `TRUNCATE ... RESTART IDENTITY`, and accepts `delete t where ...` and `alter table add column x int` (missing names). libpg_query matching the oracle on all 356 also validates the scoring pipeline.

## 2. Stress test: 213 Postgres-regression-derived files (32,244 statements, psql meta-commands stripped)
| | |
|---|---|
| Statements Postgres 16 accepts | 32,050 |
| ANTLR accepts of those | **32,050 (0 false rejections)** |
| Statements Postgres rejects | 194 |
| ANTLR also rejects | 15 (7.7%) |
| ANTLR accepts despite a Postgres **syntax** error | 171 (older syntax such as `IS OF (type)`, psql residue such as `copy ... to stdout\`, `select 2 !=-`) |
| ANTLR accepts despite a Postgres semantic error raised inside the parser | 8 (e.g. `WITH TIES` without `ORDER BY`, `INITIALLY DEFERRED` without `DEFERRABLE`) |
File-level: libpg_query accepts 149 of 213 files, ANTLR accepts all 213 (the grammar tolerates psql backslash commands). Total parse time over the 213 files: libpg_query 81 ms, ANTLR 2532 ms (about 30x slower, JIT-cold included).

## 3. Reading against ADR 0003 criterion 4 (at least 98% of statements the server accepts, and rejects what the server rejects)
- **Acceptance:** libpg_query 100%, ANTLR 100% (376 of 376 in total scope and 32,050 of 32,050 in the stress test), JSqlParser 98.3% on our corpus. All three clear 98%.
- **Rejection:** libpg_query by construction; ANTLR rejects all 12 hand-written invalid statements but only 7.7% of the invalid statements in the regression stress set. For a test database this means malformed SQL that production Postgres would refuse can slip through the grammar; our own analyzer would still reject semantic errors, so the exposed gap is syntax that is already wrong (rare in code that has ever run on Postgres).
- Criterion 4 passes for libpg_query and, on acceptance, for ANTLR.

## 4. Trade-offs that the numbers do not settle
| | libpg_query | ANTLR grammar | JSqlParser |
|---|---|---|---|
| AST | exactly Postgres's parse tree (JSON/protobuf); error messages and positions identical to Postgres | ANTLR parse tree; we build the AST ourselves | its own AST, not Postgres's |
| Fidelity to Postgres 16 | exact, tracks releases by tag (16-x, 17-x) | third-party grammar, accepts removed syntax, volunteer-maintained (a popular fork was archived 2025-11) | partial |
| PL/pgSQL bodies | has a PL/pgSQL parser (`pg_query_parse_plpgsql`) | none: `DO` bodies and function bodies are strings, a separate grammar is needed | none |
| Speed | about 30x faster | baseline | similar to ANTLR |
| Packaging | native C: macOS arm64/x64, Linux x64/arm64, Windows (MSVC makefile exists); wrapper via JNI or JNA for Java 17/21, the native-call API needs JDK 22+; native-image configuration | pure JVM, any platform; 2.7 MB generated parser class | pure JVM |
| Safety | native memory | JVM | JVM |
Note that the positioning argument against native code is weaker than it looks: zonky `embedded-postgres` already ships about 60 MB of per-platform native binaries per jar, and Testcontainers needs Docker, so a few MB of per-platform native library is within what users of this ecosystem accept (sqlite-jdbc is the usual precedent).

## 5. Alternatives noted, not tested
libpg_query compiled to WASM and run on the pure-Java Chicory runtime (removes native packaging, adds a runtime and speed cost); writing the grammar ourselves (months, rejected in the plan).

## How libpg_query was built (reproducible)
`git clone --branch 16-5.2.0 https://github.com/pganalyze/libpg_query.git && make && cc -dynamiclib -o libpg_query.dylib -Wl,-all_load libpg_query.a` (macOS), then the spike calls `pg_query_parse` / `pg_query_free_parse_result` and reads the error struct (offsets: `error` at 16, `cursorpos` at 28 in `PgQueryError`).
