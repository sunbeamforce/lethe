# 0006. Parser strategy (D2)

- Status: **accepted** by the maintainer on 2026-12-04 as recommended (libpg_query, ANTLR grammar as documented fallback). Evidence: `docs/compat/parser-spike-2026-12-04.md`.
- Date: 2026-12-04
- Decides: D2

## Context
The engine needs a Postgres SQL front end. Roadmap decision 3 chose to reuse an existing parser rather than hand-write one. The spike measured three candidates on a 356-statement corpus and a 32,244-statement stress set derived from Postgres's regression tests, with the real Postgres 16 parser (libpg_query) as ground truth.

## Decision (recommended)
Use **libpg_query** (tag matching the supported Postgres version, 16-x first) as the parser of the engine, behind our own thin native-binding layer, with per-platform native libraries bundled in the artifact (macOS arm64/x64, Linux x64/arm64, Windows x64 as the first matrix). Keep the **ANTLR grammar as a documented pure-JVM fallback** and use it in the spike harness to size leniency; do not adopt JSqlParser (98.3% acceptance, wrong AST, misses `BEGIN`, `DO`, `TRUNCATE ... RESTART IDENTITY`).

Reasons: it yields exactly Postgres's parse tree and Postgres's own syntax-error messages and positions (error fidelity for free), parses PL/pgSQL, is about 30x faster, and the grammar-version drift and leniency of the ANTLR route (rejects only 7.7% of invalid statements in the stress set, accepts syntax Postgres 16 removed) would become a standing compatibility liability for a project whose product is compatibility. The cost is native packaging and a binding for Java versions below 22 (JNI or JNA); zonky and sqlite-jdbc show that bundled native libraries are accepted in this ecosystem.

## Consequences
- M1 plan must include: a build matrix producing the native library per platform, a binding that works on Java 17+ (JNI or JNA; the JDK 22 native-call API only if the minimum Java version is raised), a protobuf or JSON reader for the parse tree, and a native-image story (D10).
- Fallback trigger: if building and shipping the native matrix costs more than one engineer-week per quarter or blocks a supported platform, switch to the ANTLR grammar with our own strictness tests against libpg_query.
- The differential harness uses libpg_query as a syntax oracle regardless of this choice.
- Not decided here: whether libpg_query-in-WASM (Chicory) is worth trying later to remove native code.
