# Lethe roadmap

## Context

Tests that run on H2/HSQLDB `MODE=PostgreSQL` and production on Postgres diverge silently (partial indexes, locking, `DO` blocks, `information_schema`, `jsonb`, Flyway never running against the test database). The usual fixes cost something: Testcontainers needs Docker, `zonky embedded-postgres` downloads and spawns real binaries, H2 is not Postgres. The user wants to **build a full Postgres-compatible engine for general Spring Boot users first, then other frameworks**, published as a public package. The maintainers' own private application is **not** a target or a benchmark of the public project; it stays a private real-world smoke test, run locally and never copied in.

This file is the outline and the source of truth for the project plan. Each milestone gets its own detailed plan, written and approved when reached. No repo, branch or code before approval.

Sizing, said once: a full engine is a multi-year effort. Every milestone ends with something usable and measurable against public suites, and each gate is a legitimate stopping point.

## Prior art (found while reviewing; this changes how the plan must justify itself)

The user's decision to build a full engine stands, but the plan must prove its niche against what already exists, and the first review missed this:
- **[pglite4j](https://gh.r-mj.com/roastedroot/pglite4j)** (experimental): real PostgreSQL 17 compiled to WASM, run inside the JVM through the pure-Java Chicory runtime, with a JDBC driver bridging an internal loopback socket. Zero install and real Postgres semantics (plpgsql, 100% fidelity for what it ships). Reported costs: about 10 MB classpath, up to 1 GB+ heap per instance, single connection (inherited from [PGlite](https://github.com/electric-sql/pglite)), only plpgsql and dict_snowball extensions. This is the closest competitor to the "Spring Boot, no Docker" pitch, and it exists today.
- **Other languages:** [pg-mem](https://npmjs.com/package/pg-mem) (Node, a TypeScript emulator, i.e. the same idea as Lethe), pgmock (Postgres in WASM), mockgres and HeliosDB Nano (Rust, Postgres wire protocol), memdb (Go on SQLite), pglite-oxide (Rust), gopglite (Go, experimental). No Java-native emulator turned up, which is the gap Lethe would fill.
- **JVM incumbents:** H2/HSQLDB (PG modes), Testcontainers (Docker), zonky `embedded-postgres` (real binaries).

What this means:
1. The honest contrast with pglite4j is **resource and concurrency, not fidelity**: an emulator can start in milliseconds with a small heap, support many concurrent connections and real MVCC interleavings, clone databases cheaply, and offer determinism hooks. WASM Postgres cannot easily do those, but it wins on fidelity. If Lethe is not clearly better on those axes, using pglite4j is the right answer.
2. A **bake-off** is therefore the first deliverable of M0 and **Gate G0** (below) decides whether M1 starts: measure H2, Testcontainers, zonky, pglite4j on start time, per-database cost, memory per test JVM, connections, and failures on the public benchmark scripts. Lethe's budgets are set from that table.
3. Collaboration is an option the plan keeps open: contributing missing pieces (concurrency, snapshot cloning) to pglite4j, or using Lethe's differential harness to test it, may beat building a competing engine. This is a decision for the user at G0, with numbers, not now.

## Product positioning (decides what we build first)

Lethe cannot win on fidelity: real Postgres via Testcontainers, `embedded-postgres` or WASM (pglite4j) is always more faithful. It has to win where those are weak, and these become designed-in features, not afterthoughts:
- **Zero install:** one Maven dependency, no Docker, no binary download, works on locked-down CI and any OS/arch the JVM supports.
- **Instant databases:** start in milliseconds; **template cloning / snapshot-restore** gives every test (or test class) a fresh migrated database in microseconds.
- **Determinism tools:** controllable clock (`now()`), reproducible sequences and UUIDs, step-by-step session interleaving for concurrency tests, fault injection (deadlock, serialization failure, lock timeout).
- **Honest compatibility:** a generated matrix of what is supported; unsupported features fail loudly with a named error, never behave differently in silence.

## Decisions made with the user

1. **Language/runtime:** Kotlin on the JVM (Maven, JUnit 5, Java 21+). Revisit distribution for non-JVM users at M9 (D10).
2. **Access:** pgwire early (loopback socket), so tests use the real `pgjdbc` unchanged; an in-process JDBC driver is optional sugar on top. Because pgwire is language-neutral, it is also the path to other frameworks.
3. **Parser:** reuse a Postgres grammar or `libpg_query` bindings, not hand-written; M0 spike chooses.
4. **Audience and goal:** Spring Boot users first (Spring Data JPA/Hibernate, JDBC, jOOQ, Flyway, Liquibase, Spring Batch/Session/Quartz/Modulith), then other frameworks (Django, Rails, Node, Go, .NET). In-memory only; persistence is backlog.
5. **Repo:** a standalone git repository (private until a gate says otherwise; no remote until approved). Name **Lethe** (the Greek river of forgetfulness: the database forgets on shutdown). Check the name on GitHub and Maven Central before any public step.

## Benchmarks are public (no private application material in the repo)

- **Spring ecosystem schemas:** the shipped `schema-postgresql.sql` and migration scripts of Spring Batch, Spring Session JDBC, Spring Integration, Spring Modulith, Spring Security (ACL/JDBC), Spring Authorization Server, Quartz.
- **Reference apps:** Spring PetClinic (Postgres profile), Spring Boot and Spring Data samples, Spring Data JPA/JDBC integration tests.
- **Libraries' own suites (subsets):** Flyway, Liquibase, Hibernate ORM, jOOQ, `pgjdbc`.
- **Postgres itself:** its regression suite (`pg_regress` expected outputs) as a long-term map of gaps, run through the differential harness rather than chased to 100%.
- **Own synthetic differential cases:** same SQL on real Postgres 16 and Lethe, comparing result sets, column types, update counts and SQLSTATE (not message text), with normalisation rules for unordered results and float formatting.
- The maintainers' own application (hundreds of migrations and test classes, PL/pgSQL `DO` blocks, advisory locks, `jsonb`, partial indexes) remains a **local, git-ignored smoke run**. It also informed the scope: `DO` blocks and advisory locks are real-world needs, so a PL/pgSQL subset and advisory locks are in the plan.

## Architecture (layers)

1. **Storage and types:** in-memory heap with MVCC row versions, B-tree/hash indexes (partial, unique, expression), sequences, Postgres types and cast rules (ints, numeric, text, bool, date/time/timestamptz/interval, uuid, bytea, jsonb, arrays, enums).
2. **Transactions:** MVCC snapshots, READ COMMITTED first, row locks (`FOR UPDATE`, `SKIP LOCKED`, `NOWAIT`), advisory locks, deadlock detection, later REPEATABLE READ and SERIALIZABLE.
3. **SQL front end:** parser (reused), analyzer (incl. parameter type inference for the extended protocol), planner (simple, index use early), executor, **PL/pgSQL subset interpreter** (`DO`, functions).
4. **Catalog:** `pg_catalog` and `information_schema` as real queryable tables (what Hibernate, Flyway, Liquibase and tools read).
5. **Access:** pgwire server (simple and extended protocol, text and binary formats); optional in-process JDBC driver.
6. **Integration layer:** `lethe-spring-boot-starter` (auto-configuration, `@DataJpaTest` friendliness, connection-details support like Boot's service connections), JUnit 5 extension, later per-ecosystem launchers.
7. **Quality harness (first):** differential testing and a **shadow proxy** (record any app's traffic over pgwire and replay each statement on real Postgres to compare), usable on any suite above.

Repo modules (decide the cut in M0): `lethe-engine`, `lethe-sql` (parser, analyzer, planner, PL/pgSQL), `lethe-server` (pgwire), `lethe-jdbc` (optional), `lethe-spring-boot-starter`, `lethe-junit`, `lethe-testkit` (differential harness and shadow proxy), `lethe-compat` (generated compatibility matrix).

## Open decisions (settled by ADRs in M0 unless stated)

- **D2. Parser:** `libpg_query` (exact syntax; native code for macOS arm64/x64, Linux, Windows and JNI) vs a pure-JVM grammar (easier packaging, friendlier to GraalVM native-image; less exact). Spike against the public benchmark scripts.
- **D3. Postgres version target:** default **16**; behaviour comes from documentation and differential tests against a real server, never from pasted server source (the Postgres licence is permissive; confirm terms before reading source).
- **D4. Collation level:** `C` only vs `en_US`-like ordering (text `ORDER BY` is a classic silent-difference area).
- **D5. Licence** (Apache-2.0 vs MIT), contribution rules, and trademark care: the name and docs must not imply endorsement by the PostgreSQL project.
- **D6. Numeric thresholds,** proposed in the gates below.
- **D7. Real Postgres for the harness in CI:** `embedded-postgres` binaries vs a service container.
- **D8. Ownership and identity.** Decided 2026-12-04: the maintainer owns the repo and package personally, and has confirmed their employment terms allow a personal public project. Still open: the git author identity for public commits (deferred until going public; a GitHub noreply address is preferred).
- **D9. Spring/Hibernate/Boot version matrix** supported (e.g. Boot 3.x and 4.x, Hibernate 6 and 7) and the support policy.
- **D10. Distribution beyond the JVM** (later frameworks): a Docker image, a GraalVM native-image binary, or per-ecosystem launchers. Keep the engine native-image-friendly from the start (little reflection, careful with JNI) so this stays open.

## Milestones and gates

**Where each milestone stands (2026-12-08):** M0 (foundations, bake-off, Gate G0) done; M1 (vertical slice), M2 (locks, SQL breadth, types, roles and privileges, row level security, Spring Boot starters) done; M3 to M5 absorbed into M2 and later work; M6 (application suites, Gate G2) **not yet run** (plan: the working plan M8-release-and-after (kept by the maintainers, not in this repository), phase P2); M7 (isolation, planner, EXPLAIN, SERIALIZABLE) done with the documented remainder in `docs/compat/serializable.md` and `docs/compat/explain.md`; M8 (hardening and publish) is the current plan; M9 and M10+ later. Detailed history: the maintainers' status log (not in this repository) and the plans in the working plans (kept by the maintainers, not in this repository).

- **M0 Foundations.** **Bake-off first** (H2, Testcontainers, zonky, pglite4j on the public benchmark scripts; table of start time, per-database cost, memory, connections, failures), then ADRs, parser spike, repo skeleton and CI, differential harness, a **gap catalogue** built from the public benchmark scripts (every SQL construct used), and a **baseline** of those suites on real Postgres 16 so Lethe is never blamed for failures that happen on real Postgres too. Budgets come from the bake-off table: engine start, time to apply the benchmark migrations, memory, and time to create a fresh database per test class. **Gate G0 (end of M0):** a written, numbers-backed report. Criteria are fixed in an ADR before measuring; see the working plan M0-foundations (kept by the maintainers, not in this repository): the measured engine floor is at least 10x better than real-Postgres candidates on one axis, within 3x of H2, H2 demonstrably diverges from Postgres on a meaningful share of the corpus, concurrency and locks have a credible plan, the parser covers the corpus, and demand evidence exists. Then the user decides: continue, collaborate with pglite4j, or stop. No M1 code before G0 passes.
- **M1 First vertical slice, niche-first (revised 2026-12-04 after the Gate G0 decision; replaces the old M1 core engine, M2 pgwire and the DDL/catalog/cloning parts of M4).** Parser (libpg_query, ADR 0006) to pgwire in one slice, ordered so each step runs real pgjdbc, Hibernate, Flyway and Liquibase: types and codecs, catalog and copy-on-write MVCC READ COMMITTED storage, executor breadth, Postgres-specific DDL (partial and expression indexes, generated columns, `ON CONFLICT`, `RETURNING`), catalog virtual relations the clients query, shadow proxy, PetClinic smoke. Plan: the working plan M1-core-engine (kept by the maintainers, not in this repository) (approved 2026-12-04; 22-29 engineer-weeks, an estimate). **Gate G1** (the real go/no-go) is defined there.
- **M2 (merged into M1 on 2026-12-04).** Wire protocol work is part of the M1 vertical slice; see M1.
- **M2 (new, approved 2026-12-04): locks first, then SQL breadth, jsonb, PL/pgSQL subset and the Spring Boot starter.** Plan: the working plan M2-locks-then-sql-breadth (kept by the maintainers, not in this repository); it absorbs the M3 steps below.
- **M3 Transactions and locks (absorbed by the new M2, steps M2.0-M2.4).** BEGIN/COMMIT/ROLLBACK, savepoints, READ COMMITTED MVCC, `FOR UPDATE` (+ `SKIP LOCKED`/`NOWAIT`), advisory locks, a controllable scheduler for step-by-step session interleavings. (After the M1 revision, M1 already contains MVCC READ COMMITTED visibility and plain row write waits; M3 adds lock modes, `SKIP LOCKED`/`NOWAIT`, deadlock detection, advisory locks, savepoint refinements and the controllable scheduler. Design: the working plan M3-concurrency-design-note (kept by the maintainers, not in this repository).)
- **M4 DDL, catalog, PL/pgSQL subset, cloning.** All DDL forms used by the benchmark scripts (`ALTER TABLE` family, partial and expression indexes, constraints, `RENAME`, `GENERATED` columns), catalog sufficient for Flyway, Liquibase and Hibernate `validate`, `DO` blocks and functions, template cloning. **Gate G1:** Flyway and Liquibase apply the public migration suites, Hibernate `ddl-auto=create`/`validate` work on a sample model, and every Spring-project Postgres schema script applies, with the resulting `information_schema` matching real Postgres 16 for tables, columns, constraints and indexes. Failure means stop or re-scope. (After the M1 revision, the DDL, catalog and cloning parts are in M1; M4 keeps PL/pgSQL `DO` blocks and functions, `LATERAL`/remaining DDL forms and the full Gate G1 originally defined here.)
- **M5 Rich SQL and types.** CTEs, window functions, subqueries, set operations, `ON CONFLICT`, `RETURNING`, `DISTINCT ON`, `LATERAL`, `generate_series`, `date_trunc`, `ILIKE`/regex, function library, `jsonb` operators, arrays, enums, `numeric` precision, timestamptz and zone rules, `now()` semantics, `interval`.
- **M6 Spring Boot suites and starter.** `lethe-spring-boot-starter` plus runs of PetClinic, Spring Data JPA/JDBC samples, Batch/Session/Quartz/Modulith integration tests, a jOOQ sample and subsets of the Hibernate and Flyway suites, each baselined on real Postgres in M0. The shadow proxy compares every statement with real Postgres 16. **Gate G2:** at least 95% of the selected suites' tests pass (the rest listed with reasons) and **zero unexplained result differences** in the shadow run. **Review checkpoint.**
- **M7 Planner, performance, isolation II.** Cost-based choices where measurement demands, `EXPLAIN`, REPEATABLE READ and SERIALIZABLE, deadlock detection, fault-injection hooks, snapshot/restore per test. Meets the M0 budgets.
- **M8 Hardening and publish.** Compatibility matrix generated from the suites, fuzzing, docs and a quick-start for Spring Boot, `SECURITY.md`, signing keys and 2FA on the publishing account, reproducible builds, semver 0.x meaning "experimental", Maven Central via Sonatype Central (verified namespace). **Gate G3:** a fresh clone builds and passes, dependency licences audited, no private material in the repo or history. Publishing needs explicit approval.
- **M9 Other frameworks.** Because the engine speaks pgwire, each ecosystem is a compatibility run plus a launcher: Python (psycopg, SQLAlchemy, Django), Ruby (ActiveRecord), Node (pg, Prisma, TypeORM), Go (pgx), .NET (Npgsql). Each gets its own short plan, public-suite baseline and matrix section; distribution per D10.
- **M10+ Backlog.** Extensions, persistence, logical decoding, further types.

Order can change if the benchmarks say so. Gates record measured numbers and velocity before further commitment. Effort bands go into each milestone plan; none promised here because the first honest numbers arrive with M0-M1. **Off-ramp, the same at every checkpoint:** recommend `embedded-postgres`/Testcontainers and keep Lethe as an experiment.

## Top risks

| Risk | Mitigation |
|---|---|
| Fidelity can never match real Postgres, and **pglite4j already gives zero-install real Postgres on the JVM** | Gate G0 bake-off decides with numbers; positioning on start time, heap, concurrency, cloning, determinism; re-validate with real users at G2 before investing in M7-M9; collaboration with pglite4j kept as an option |
| Name clash (Lethe is a common name) | Check GitHub, Maven Central and existing database projects at M0; keep a fallback name list (Mneme, Mnemosyne) |
| Scope never ends | Audience fixed per phase; gates G1-G3; unsupported features fail loudly and are listed |
| Silent wrong results (worst case for a test DB) | Differential suite from M0, shadow proxy at M6, SQLSTATE and result comparison, zero-unexplained-difference gate |
| Single maintainer and context loss across sessions | Repo-resident plan, STATUS.md, ADRs, CLAUDE.md; one milestone plan at a time |
| Parser packaging (native code on four platforms) | M0 spike; pure-JVM grammar is the stated alternative |
| Test-suite slowness (many contexts, naive executor) | Early index use (M1), template cloning (M4), budget measured in M0 |
| Legal, trademark and ownership surprises | D5, D8; no copied server source; no private material in the repo |
| Spring and Hibernate move fast (Boot 4, Hibernate 7 introduce new catalog queries) | D9 version matrix, CI against the latest Boot and Hibernate from M6 |

## Where the plan lives and how it is maintained

`~/.claude/plans/` is session scratch, not version-controlled, and once lost a plan to an overwrite. The plan moves into the project:

```
lethe/
  CLAUDE.md          build/test commands, conventions, how to resume work cold
  README.md          what it is, status, compatibility summary
  docs/
    ROADMAP.md       this outline, the long-lived plan
    STATUS.md        current milestone, next step, open problems (updated every session)
    adr/NNNN-*.md    one short ADR per decision; a changed decision is a new ADR, never an edit
    plans/Mx-*.md    one detailed plan per milestone, written and approved before its code
    compat/          gap catalogue, later the generated compatibility matrix
    CHANGELOG.md
  bench/             git-ignored local runners (private smoke runs)
```

Rules: (1) milestone plan approved before its code; (2) at milestone end its plan gets a "Done / deviations" section, and `STATUS.md` and `ROADMAP.md` are updated in the same commit; (3) gates are recorded with measured numbers; (4) a memory note in Claude's memory directory points at the repo path so a new session finds it; (5) the repo carries everything a cold session needs, because the work will outlive any conversation.

## Constraints that stay in force

Plan approval before any repo, branch, worktree or code; other projects' checkouts belong to other sessions and are not touched; nothing is pushed or published without being asked; no private or third-party application code, data or names enter the Lethe repo.
