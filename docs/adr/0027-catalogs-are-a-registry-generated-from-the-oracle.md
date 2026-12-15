# 0027. The built-in catalog rows are a registry in Kotlin source, generated once from real servers

- Status: accepted by the maintainer on 2026-12-15 (plan M10 W4, decisions 1 to 5)
- Date: 2026-12-15
- Refines: ADR 0007 (clean-room rule: behaviour from documentation and differential tests, never from server source)

## Context
Tools read the system catalogs (`psql` `\d`, JDBC metadata, ORMs, `pg_dump`). Lethe implements built-in functions, operators, casts and types as code and has nothing that says, for each of them, what its signature, volatility, strictness or oid is, so `pg_proc`, `pg_operator`, `pg_cast`, `pg_type` and their relatives are missing or hold user objects only (catalog coverage report: 98 of 140 `pg_catalog` relations missing). Built-in oids below 10000 are the same in every installation; objects created while a cluster is initialised (SQL-defined functions, text search configurations and dictionaries, the `information_schema` views) get oids from 12000 up that differ between majors and minors.

## Decision
1. **The registry is Kotlin source** (`lethe-engine/.../registry/*Data.kt`): for each catalog relation the rows every cluster has, as one text line per row in string constants, with the majors that have the row. It is **generated once** by `tools/catalog-snapshot.py` from the output of `CatalogDumpTest`, which reads the catalogs of real PostgreSQL 16, 17, 18 and 19 (the oracle binaries of the differential tests) with ordinary `SELECT`s, and **maintained by hand from then on**, reviewed like code. The generator stays as `--check`: it reads a real server again and reports drift (a new minor, a function added), as `tools/wasm/build-wasm.sh --check` does for the parsers.
2. **No server source file is read or copied.** The rows are observations of a running server (name, signature, flags, oid, the one-line description), the same method as every differential test. The descriptions are text written by the PostgreSQL project: the licence text goes into NOTICE, counsel gets a specific question, and a build switch can remove the descriptions.
3. **All of PostgreSQL's rows are shown.** Each function also carries whether Lethe implements it; a function it lacks fails with a named error when called (`0A000`), never a different answer.
4. **Oids are exact only where the server guarantees them** (below 10000); the others are exact for the minor they were read from, which the registry records. Oids of user objects start at 16384 and are not claimed to match the server's.
5. **Budget:** at most 3 MB added to the jar and +0.5 s on the first use of a catalog. Measured at generation: about 0.6 MB (compressed) and 32 ms to read every relation of one major.
6. **Why Kotlin source and not data files:** the maintainer's choice, so that the registry is reviewed and edited in the code base. The JVM limits one class constant to 64 KB, so each relation is split into constants of at most 60,000 bytes.

## Consequences
* A new minor or major is a command (`CatalogDumpTest` for each oracle, then `catalog-snapshot.py`) and a reviewed diff.
* The source tree grows by about 2.2 MB of generated text; the jar by about 0.6 MB.
* The catalog relations of the engine are built on the registry in the next stages (W4b to W4e); until then the registry is read by one test only.
* Alternative not chosen: declaring every built-in once with its implementation attached (a rewrite of hundreds of functions, 6 to 8 weeks).
