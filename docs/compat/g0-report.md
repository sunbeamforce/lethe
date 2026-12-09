# Gate G0 report (M0 result), 2026-12-04

Status: **final report; the maintainer decided on 2026-12-04: continue to M1, narrowly (plan: working plan M1-core-engine (not in this repository), awaiting approval).** Criteria are fixed in ADR 0003 and refined by ADR 0005; nothing in them was changed after results existed. Measurements: `docs/compat/` (all raw data under `raw/`). Decision rule (ADR 0003): criteria 1-4 are mandatory for "continue"; criteria 5-7 are judged by the maintainer.

## 1. Verdict per criterion
| # | Criterion | Result | Evidence |
|---|---|---|---|
| 1 | Floor at least 10x better than every real-Postgres candidate (default and tuned) on at least one axis | **Met** (memory clear; clone borderline) | Per-database memory about 25x or more better (heap increment about 0.2 MB vs 5-16 MB of server/container memory). Migrated clone 8.6-10.7x better than the best candidate (Testcontainers tuned, 35 ms vs 3.3-4.0 ms): noise-sensitive. Empty database 9-14x. JVM-inclusive cold start 4-12x. `engine-floor-2026-12-04.md` |
| 2 | Floor within 3x of H2 on cold start, clone/reset, per-database memory | **Met** | cold start 1.65x, reset 0.5-2.5x, memory 1.0x. Empty-database creation is 4.7x H2 (not in the criterion): each new database costs a TCP connect and auth over the wire |
| 3 | H2 diverges from real Postgres on at least 15% of items (any group) | **Met on the synthetic group, with selection bias stated** | synthetic features 25 of 33 (76%); real clients 3 of 15 scenarios, all hand-written Postgres DDL; PetClinic Postgres scripts 6 of 62 statements (10%); public Spring schemas 0%. ORM-generated SQL does not diverge. Noise floor between two real Postgres builds about 6%. `synthetic-2026-12-04.md`, `client-scenarios-2026-12-04.md`, `petclinic-2026-12-04.md` |
| 4 | Parser accepts at least 98% of what the server accepts and rejects what it rejects | **Met** with libpg_query | 100% by construction; ANTLR accepts 100% (32,050 of 32,050 regression statements) but rejects only 7.7% of invalid ones; JSqlParser 98.3%. ADR 0006 accepted. `parser-spike-2026-12-04.md` |
| 5 | Credible plan for concurrency, `FOR UPDATE`/`SKIP LOCKED`, advisory locks | **Design note, unproven** (judged: credible) | the working plan M3-concurrency-design-note (kept by the maintainers, not in this repository): MVCC, row and advisory locks, deadlock detection with Postgres's 1 s delay, multi-session differential scripts. Nothing implemented; the floor spike has no locks |
| 6 | Gap catalogue shows a bounded feature set | **Bounded on this corpus** (judged: yes, with a small-corpus caveat) | `gap-catalogue.md`: 17 statement kinds, 33 syntax features, 47 functions (long tail), 20 operators in 344 statements |
| 7 | Demand evidence, or the maintainer accepts building without it | **Maintainer accepts the public web survey as sufficient (2026-12-04); no interviews** | Strong public evidence for H2 fidelity pain; moderate for container startup and per-fork cost; none for per-database memory and none for a new engine as such. `demand-evidence-2026-12-04.md`, `demand-evidence-part2-web-2026-12-04.md` |

## 2. What this report does not satisfy (disclosed)
- **Method rule not met:** ADR 0003 asks for the whole bake-off repeated in three sessions on different days with spread reported. Only **one session** was run (on a loaded laptop, load average 7-26), so all timing numbers are single-session, indicative values. The floor's own empty-database median varied 2.8-4.1 ms across two runs. The criteria 1 and 2 verdicts hold with margin on memory and on cold start, but the clone ratio (8.6-10.7x) could fall below 10x in another session.
- **Candidates:** pglite4j measured as Postgres 17.5 against a Postgres 16 oracle without a 17 oracle run; it is also unusable after the first SQL error, so it only has partial results. It is not a viable partner (18 stars, one issue).
- **Selection bias:** the 76% divergence comes from scripts I wrote to probe Postgres-specific features; real applications use few of them.
- **The floor is a lower bound,** a toy store with no types, constraints, catalogs, indexes, locks or MVCC. A real engine adds costs (estimates in `engine-floor-2026-12-04.md`), and per-database memory in particular must share catalogs and storage copy-on-write to keep its advantage.
- **Not tested:** Hibernate schema validation, Flyway and Liquibase against the floor (the `pg_catalog` queries behind `DatabaseMetaData`): the main remaining M2 risk.

## 3. Recommendation (the maintainer decides)
ADR 0003's rule gives **continue**, since criteria 1-4 are met. My recommendation is **continue, narrowly, with the next checkpoint being a hard gate**, for these reasons and with these conditions:
- **Why continue:** the technical case is real and measured (a wire-protocol engine that real pgjdbc and Hibernate talk to unchanged, 9-25x lighter than real Postgres to create, clone and hold, near H2 on start, reset and footprint); H2's gap is real for hand-written Postgres SQL; public evidence shows people want real semantics without Docker's cost; the parser question is settled.
- **Why narrowly:** the audience is teams with Postgres-specific native SQL or migrations who want them exercised in fast tests, not all Spring teams. Demand for a *new engine* (rather than better Testcontainers and zonky use) is unproven. A multi-year engine is a large bet on that.
- **Conditions:**
  1. Run the two missing bake-off sessions early in M1 (a quieter machine, different days) and record the spread; if clone or memory ratios fall below 10x, say so in the M1 review.
  2. M1's scope is chosen for the demonstrable niche first: Postgres-specific DDL and native SQL (partial and expression indexes, `ON CONFLICT`, `RETURNING`, `DO` blocks, `timestamptz`, `generate_series`), real pgjdbc over pgwire, Flyway and Liquibase applying public migration suites.
  3. **Gate G1 (all public Spring and PetClinic Postgres scripts plus Flyway and Liquibase suites apply, schema matching real Postgres 16) is the real go/no-go**; the off-ramp stays: recommend zonky and Testcontainers plus the differential harness as the published result.
  4. Early checks: Hibernate schema validation and Flyway through the wire path (M2), and per-database memory with catalogs included.
- **Alternatives the criteria allow:** *collaborate* is not attractive (pglite4j has no users and fails after the first error; zonky is healthy but is a binary wrapper whose maintainers have not asked for an engine); *stop* with a published result (the differential harness, bake-off method and H2-gap catalogue are useful on their own) remains available at any later gate.

## 4. Decisions needed from the maintainer
1. Continue to M1 as above, collaborate, or stop (this report recommends continue, narrowly).
2. If continue: approval to write the M1 milestone plan (CLAUDE.md rule: no code before an approved plan).
3. Later: git identity for public commits, the LICENSE/NOTICE files and the name check, before anything is public (ADRs 0002, 0011).
