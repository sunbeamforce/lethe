# Demand evidence, part 1: public issue trackers (M0 WP9, 2026-12-04)

Scope: what the public trackers of the three real-Postgres test options say. Part 2 (3-5 conversations with Spring developers, Stack Overflow and Spring Boot guidance) needs the maintainer and is **not done**. GitHub API, unauthenticated reads on 2026-12-04; counts are from those reads.

| Project | Stars | Activity | What its issues are about |
|---|---|---|---|
| zonky embedded-postgres (Apache-2.0) | 493 | pushed 2026-11-21, 14 open | mostly Postgres binary version bumps (14.x, 17.9, 18 support) and dependency CVEs; user problems: **"ORDER BY not working with capital case"** (collation differences, the same effect we measured), **"Consider enable Apple Silicon binaries by default"** (open; the Rosetta trap we hit), initdb failing in Docker/AlmaLinux, file lock not released on startup failure, conflicting dependency versions, extensions and PostGIS, `\` psql commands |
| Testcontainers for Java | 8,782 | pushed 2026-11-30, 662 open | only 4 issues match Postgres plus slow/startup; the closest are setup problems (singleton container with Flyway, not starting in a Bitbucket pipeline, startup timeout not honoured); no template-database or tmpfs performance threads |
| pglite4j (Apache-2.0 per GitHub and its LICENSE file) | 18 | pushed 2026-07-02, 0 open, 1 issue ever | nothing: negligible adoption |

## What it says, and what it does not
- **The "Postgres in tests without Docker" niche is already served and active** (zonky, 493 stars, maintained). Its users hit **fidelity** problems (collation, locale), **platform** problems (Apple Silicon, Docker containers, locked-down CI) and **extension** needs, not speed or memory.
- **Nobody files "per-database cost" or "memory" issues**, in any of the three trackers. This is weak evidence of low pain, not strong: people rarely file performance tickets, and teams may simply have adopted the workarounds we measured (rollback isolation, template databases, a shared container).
- **pglite4j has no users to speak of**, so the competitive pressure from WASM Postgres is currently low (and its error-recovery failure would surface quickly if it had).
- The fidelity complaints in zonky's tracker match the project's strongest evidence (collation, platform differences); the speed and footprint axes, where a purpose-built engine wins by 10x or more, are **not** visible as user pain here.

## Gate G0 criterion 7
Not met yet on evidence: trackers show demand for fidelity and zero-Docker convenience, not for the axes where Lethe wins. Either part 2 finds that Spring teams do feel the per-database and per-fork cost (for example suites that create a database per test class, or many forks), or the maintainer accepts building without that evidence (ADR 0003 allows this explicitly).

## Part 2 interview guide (for the maintainer, 3-5 Spring developers)
1. How do your integration tests get a database today (H2, Testcontainers, a shared dev database, embedded Postgres)? Why that one?
2. Production is Postgres: has an H2-only test ever passed while production failed (or the reverse)? What was it (native query, migration, a Postgres feature)?
3. Do you write native SQL or Postgres-specific migrations (partial/expression indexes, `ON CONFLICT`, `RETURNING`, JSON, arrays, advisory locks)? Are they exercised in tests?
4. How long does your test suite take, how many Spring contexts or databases does it create, and does database startup or per-test reset show up in the profile?
5. Do you fork test JVMs in parallel? Does CI have Docker? Have you hit Docker-less or Apple Silicon problems?
6. What would make you switch: faster, no Docker, exact Postgres behaviour, deterministic concurrency tests, something else? What would stop you (trust, version lag, missing features)?
