# 0020. The WebAssembly parser is the default; the native parser is an optional module (P3.1)

- Status: accepted
- Date: 2026-12-09
- Supersedes: the parser delivery and native-loading parts of ADR 0006 and ADR 0014 (JSON parse tree and its reader stay as decided there). Evidence: `docs/compat/wasm-parser-spike-2026-12-08.md` (rounds 1 to 3), the working plan M8-P3-release-engineering (kept by the maintainers, not in this repository).

## Context
Lethe parses SQL with the real PostgreSQL parser (libpg_query). Delivering it as a native library through JNA means that every start on JDK 24 and later prints a native-access warning (the JDK says it will become an error), that each platform needs its own library (none for Windows or musl Linux), and that a fresh clone cannot parse until the libraries are built locally.

## Decision
1. **Default parser: libpg_query 16-5.2.0 and 17-6.2.5 compiled to WebAssembly (emscripten 3.1.74 in a pinned Docker image, `tools/wasm/build-wasm.sh`), translated to classes at build time by the Chicory compiler plugin, run by the pure-Java Chicory 1.7.5 runtime.** Modules are committed under `lethe-sql/src/main/resources/lethe/wasm` with a manifest of source commits, image digest and SHA-256; CI rebuilds and compares (the rebuild is byte-identical).
2. **Two build changes keep it fast:** `splitgram.py` splits the bison action switch so that no function exceeds the JVM method limit, and the link runs at -O1 so the optimiser does not inline the parser back into one huge function; the plugin runs with `interpreterFallback=FAIL` so a regression fails the build instead of making parsing 20x slower.
3. **The native parser stays available** as the module `lethe-parser-native` (JNA, per-platform libraries), selected with `-Dlethe.parser=native`. There is no silent fallback in either direction.
4. Wasm32 differences are handled at the boundary: `FETCH ALL` (a 64-bit `long` in the native tree) is restored by `WasmParser`; long statements run on a large-stack thread; a stack-depth failure becomes SQLSTATE 54001, an interrupted wait 57014, a trapped or exhausted instance 53200 (the instance is discarded).

## Consequences
* Measured (JDK 21, Apple silicon): identical parse trees, errors and PL/pgSQL trees against native; about 57 us per statement against about 36 us native; about 80 to 110 ms once per JVM (cold start to first parse 0.16 s); no JDK warning on 25 and 26; about 0.5 MB compressed per major.
* The user's dependency is `lethe-sql` alone; Windows and musl Linux work with the default parser.
* The generated code and modules are tied to Chicory 1.7.5 and emscripten 3.1.74; changing either is a new build and a new manifest line.
* Native code that crashes on pathologically deep input (the JVM dies) is no longer the default behaviour.

## Alternatives rejected
Native only with a documented JDK flag (warning stays, platform matrix and signing work stay); the Chicory runtime compiler (250 to 380 ms per JVM, breaks the cold-start criterion of ADR 0003); a hand-written or ANTLR parser (ADR 0006).
