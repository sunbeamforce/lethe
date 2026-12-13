# Roadmap

Lethe is a PostgreSQL-compatible in-memory database for application tests on the JVM. This page says what it is for, where it stands and where it is going. What is covered today is in the generated [compatibility matrix](compat/matrix.md); what CI proves is in [ci-claims.md](compat/ci-claims.md); the decisions behind the design are in [adr/](adr/).

## What Lethe is for
Real PostgreSQL (Testcontainers, embedded server binaries, WebAssembly builds) is always more faithful than an emulator, so Lethe does not compete on fidelity. It aims to be better where those tools are weak:
* **Zero install:** one Maven dependency, no Docker, no binary download, any platform with a JDK 17 or later.
* **Instant databases:** about a quarter of a second from JVM start to the first answered query ([measurements](compat/benchmark-refresh-2026-12-09.md)); a fresh migrated database per test class in a few milliseconds by copying a template; reset between tests in well under a millisecond when a test wrote little.
* **Determinism tools:** step-by-step session interleaving for concurrency tests, controllable behaviour of locks and deadlocks.
* **Honest compatibility:** what is covered is measured against a real server, and what is not supported fails with a named error instead of behaving differently in silence. Lethe is not a replacement for one run against real PostgreSQL before a release ([what Lethe is not](guides/what-lethe-is-not.md)).

## Where it stands (0.1.0, experimental)
* PostgreSQL 16 and 17 behaviour: SQL and types, MVCC transactions up to SERIALIZABLE, all table and row lock modes, advisory locks, catalogs and `information_schema`, roles, privileges and row-level security, PL/pgSQL, partitions, `MERGE`, full text search, large objects, exact `EXPLAIN` for the shapes it models.
* The PostgreSQL wire protocol, so the normal `pgjdbc` driver, Flyway, Liquibase and Hibernate work unchanged (other JDBC tools such as jOOQ are expected to, but are not yet checked); a JUnit 5 extension; Spring Boot 3.2+ and 4.x starters.
* The parser is PostgreSQL's own, compiled to WebAssembly and run in pure Java; an optional module runs the native library.
* Evidence: differential tests against real PostgreSQL 16.16 and 17.12 (hundreds of statement corpora, multi-session scripts and lock scenarios), the Hibernate ORM subset, the Spring Data examples and Spring PetClinic ([G2 report](compat/g2-report.md)).
* Version 0.x means experimental: anything may change between minor releases; [api.md](api.md) lists what is supported.

## Next
Roughly in this order, driven by what users hit first:
1. **More `EXPLAIN` shapes:** full joins, semi and anti joins, three-table joins (today they are refused with a named error, never printed wrong).
2. **SERIALIZABLE remainder** and further isolation corner cases ([serializable.md](compat/serializable.md)).
3. **Further PostgreSQL majors** as they are released (the engine selects a version profile per JVM).
4. **Other frameworks**, since the engine speaks the PostgreSQL protocol: compatibility runs and launchers for Python (psycopg, SQLAlchemy, Django), Ruby (ActiveRecord), Node (pg, Prisma, TypeORM), Go (pgx) and .NET (Npgsql), each with its own evidence.
5. **Evidence still missing:** Spring Batch, Spring Session and Quartz own tests, jOOQ's suite, Flyway's and Liquibase's own suites, PostgreSQL's regression suite as a long-term gap map.
6. **Backlog:** extensions beyond the allow-list, persistence, logical decoding, further types.

## How decisions are made
* Behaviour comes from the PostgreSQL documentation and from differential tests against a real server, never from PostgreSQL's server source code.
* A new feature comes with a differential case that must match a real PostgreSQL, including the SQLSTATE; unsupported features fail loudly and are listed.
* Decisions are recorded as short ADRs; a changed decision is a new ADR, never an edit of an old one ([adr/](adr/)).
* Contribution rules are in [CONTRIBUTING.md](../CONTRIBUTING.md).

## Risks we watch
* **Silent wrong results** (the worst case for a test database): the differential suites and the refusal of unmodelled features are the defence.
* **Scope without end:** the audience is application tests; everything else is out of scope ([what Lethe is not](guides/what-lethe-is-not.md)).
* **Frameworks move fast** (new Spring Boot and Hibernate releases bring new catalog queries): CI runs against the latest Boot lines and the compatibility notes say which versions are tested.
* **Single-vendor runtime:** the parser runs on the Chicory WebAssembly runtime (embedded and relocated); the optional native module is the fallback ([ADR 0020](adr/0020-webassembly-parser-default.md), [ADR 0021](adr/0021-chicory-relocated-inside-lethe-sql.md)).
