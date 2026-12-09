# 0003. Gate G0 pass criteria and measurement method

- Status: accepted
- Date: 2026-12-04
- Decides: D6
- Written **before any measurement**. Changing a criterion after results exist requires a new ADR that supersedes this one and states why.

## Context
M0 exists to decide whether a purpose-built Postgres-compatible in-memory engine is worth building, given H2, Testcontainers, zonky embedded-postgres and pglite4j. Without fixed criteria, results can be read to suit any conclusion.

## Decision

### Mandatory criteria (all four must pass to recommend "continue")
1. **Speed and memory against real Postgres.** The measured engine floor (M0 WP8 spike) is at least **10x better** than every real-Postgres-based candidate in **both** its default and tuned form (Testcontainers, zonky, pglite4j) on at least one of: cold start, migrated-clone time, reset-between-tests time, per-database memory (median, N=10 databases).
2. **Speed and memory against H2.** The floor is within **3x of H2** (median) on cold start, migrated-clone/reset time and per-database memory, so choosing Lethe over H2 costs little.
3. **The pain is real.** H2 (`MODE=PostgreSQL`), measured by the differential harness against real Postgres 16, fails or silently differs on at least **15%** of corpus items (scripts plus captured client-traffic statements, counted per statement for traffic and per script for schema scripts, each reported separately; the rule applies to either).
4. **Parser coverage.** The chosen parser accepts at least **98%** of corpus statements that real Postgres 16 accepts, including captured client traffic, and rejects statements the server rejects.

### Judged criteria (the maintainer decides from the evidence)
5. A credible written plan for multi-connection concurrency, `FOR UPDATE`/`SKIP LOCKED` and advisory locks, which single-connection pglite4j does not offer.
6. The gap catalogue shows the Spring Boot ecosystem's needed feature set is bounded (no dominant feature out of reach).
7. Demand evidence (WP9) shows unmet need on the axes where Lethe wins, or the maintainer accepts building without it.

### Method rules
- Median and p95 over 20 runs after 5 warm-ups; whole bake-off repeated in three separate sessions on different days; report spread.
- Real-Postgres candidates are always also measured tuned (`fsync=off`, `synchronous_commit=off`, `full_page_writes=off`, data directory on tmpfs where possible, container reuse on), so Lethe is compared with the best honest alternative.
- Cold start is timed with wall-clock from outside the JVM. Each candidate runs in its own JVM per run.
- The WP8 spike result is a **lower bound** (a plain in-memory store), reported as such with the headroom a full engine would use.
- Raw data, scripts, configs and exact versions are committed; maintainers of compared projects see the method and numbers before publication.

### Outcomes
- All mandatory criteria pass: recommend **continue** (maintainer decides).
- A mandatory criterion fails: recommend **collaborate** (contribute to pglite4j, keep the harness) or **stop** (publish bake-off and harness). Continuing anyway needs a signed-off ADR with a written reason.

## Consequences
The thresholds are deliberately demanding; a failure is a valid, useful result of M0, not a defect of the process. If the evidence shows a threshold was badly chosen, that is a new ADR before the result is interpreted, never an edit.
