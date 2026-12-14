# 0026. Where the PostgreSQL 18 and 19 parsers come from

- Status: accepted by the maintainer on 2026-12-14 (follow-up of ADR 0024, which made 16, 17, 18 and 19 the supported majors)
- Date: 2026-12-14

## Context
Lethe parses SQL with PostgreSQL's own grammar, compiled to WebAssembly from [libpg_query](https://github.com/pganalyze/libpg_query), one module per major (`lethe-sql/src/main/resources/lethe/wasm`, built by `tools/wasm/build-wasm.sh`). Checked on 2026-12-14: upstream has release tags only for 16 (`16-5.2.0`) and 17 (`17-6.2.5`); for 18 there is the branch `18-latest` (PostgreSQL 18.6, last commit 2026-12-08) and no tag; there is nothing for 19, which was released on 2026-11-19. libpg_query is not a reimplementation: it downloads the PostgreSQL release tarball, applies 17 patches, extracts the parser sources with a libclang script and compiles them.

Tried on 2026-12-14: upstream's method applied to the PostgreSQL 19.0 tarball in a Ruby 3 container. All 17 patches apply (one hunk needed adapting), the extraction and the node support generation succeed, and the result builds with the same emscripten image as 16 and 17 once five things that 19 changed are handled. The module parses 19-only syntax (`REPACK`, virtual generated columns) and reports version 190000.

## Decision
1. **18** is built from `18-latest` **pinned by commit** (`f3e67f63…`, 2026-12-07, the last commit before upstream replaced the PL/pgSQL JSON output with a generated format; Lethe reads the format of 16 and 17, and an adapter for the new one is not written), with the same build as 16 and 17. It moves to the tag when upstream creates one.
2. **19** is built by `tools/wasm/pg19/prepare.sh`: upstream's own extraction run on the PostgreSQL 19.0 tarball (its SHA-256 is checked against the value published beside it), starting from the same pinned 18-latest commit. Everything that differs from upstream is in that script or in `tools/wasm/pg19/`: one adapted patch hunk, a Linux path for libclang, the 18 configuration header with 19's version numbers and no CPU extensions, the settings tables of 18 (19's generated tables name thousands of server variables), the removal of two server variables 19 deleted, and a build that leaves out the protobuf output, the deparser and the statement summary (Lethe uses the JSON output only). **None of the changes touches the grammar.**
3. **When upstream publishes a 19 release** (or a 19 branch), the module is rebuilt from it and `tools/wasm/pg19/` is deleted.
4. The PL/pgSQL JSON of all four majors (at the pinned commits) omits the variable that `RETURN` and `RETURN NEXT` name (`retvarno`, commented out upstream); the build writes it. The interpreter uses it, which replaces a lookup of the variable's name in the function text.

## Consequences
* Lethe depends on a pinned commit of an untagged branch for 18, and on its own port for 19, until upstream catches up. The modules are reproducible (`build-wasm.sh --check`), and the manifest records the commit and, for 19, the PostgreSQL version and the port.
* The port was verified by parsing, not by Lethe's whole test suite; the 19 profile's differential results (ADR 0024) are what shows whether the parser is good enough.
* Licences: libpg_query is BSD-3-Clause and PostgreSQL's sources are under the PostgreSQL licence; the notices already cover both, and the 19 module carries the same notices as 16 and 17.
