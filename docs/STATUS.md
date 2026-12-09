# Status

**Date:** 2026-12-09. **Phase:** feature work through M7 is done and verified; the project is being prepared for a first public release (plan: the working plan M8-release-and-after (kept by the maintainers, not in this repository), approved 2026-12-08). Nothing has been pushed or published; all commits are local.

## What works (verified against a real PostgreSQL 16.16)
* In-memory Postgres-compatible engine over the PostgreSQL wire protocol, used with the unchanged `pgjdbc` driver, Flyway, Liquibase and Hibernate; JUnit extension and Spring Boot 3 and 4 starters.
* Differential evidence: 127 synthetic SQL corpora identical, 296 generated lock scenarios and 217 multi-session scripts identical, 8 public scripts, migration evidence sets at zero gaps, a SERIALIZABLE schedule fuzzer (0 of 300 schedules differ at 400 rows; 3 of 100 at 1,500 rows).
* `EXPLAIN` prints exact plans for the shapes it models (single-table queries, two-table inner, left and right joins) and refuses the rest with SQLSTATE 0A000: about 1% silently different on untouched query sets (`docs/compat/explain.md`).
* Details by area: `docs/compat/` (table locks, merge, layout, serializable, explain, privileges, row level security, relation sizes, checkpoints).

## What is next
1. **M8 phases** (see the plan): P0 truthful documentation and the name search (done), P1 package rename to `com.sunbeamforce.lethe` (done 2026-12-08, Maven groupId `com.sunbeamforce`), P1c public API surface (done: `docs/api.md`), P1b PostgreSQL 16 and 17 profiles (done 2026-12-08: 17.12 differential run identical to 16, gaps in `docs/compat/pg17-known-gaps.md`), P2 Gate G2 (done 2026-12-08, `docs/compat/g2-report.md`: PetClinic, Spring Data examples and 3,467 Hibernate tests identical to PostgreSQL after fixes; shadow replay of 138,000 statements explained), P3 release engineering (plan the working plan M8-P3-release-engineering (kept by the maintainers, not in this repository), approved 2026-12-09: P3.1 WebAssembly parser by default with the native parser as the optional module `lethe-parser-native`, P3.2 licences, P3.3 publishable modules and the Central dry run, P3.4 CI and release workflows (written, not run: no remote), P3.5 community files (CLA, trademark texts are drafts for a lawyer), P3.6 PostgreSQL 17 and Boot version-matrix evidence, P3.7 documentation done; P3.8 the local gate is next), P4 history and identity audit (done 2026-12-09, Gate G3 passed on the squashed export; backup bundle in `lethe-archive`; the private repository gets only the squashed history), P5 step-by-step publish (plan approved 2026-12-09, the working plan M8-P5-publish (kept by the maintainers, not in this repository): six owner actions and eight approval points; rehearsed locally: workflows linted, the Central upload captured through a mock Portal, signing with a throwaway key verified; P3b embedded and relocated Chicory in `lethe-sql`, ADR 0021).
2. After the first release: the remaining EXPLAIN shapes (FULL joins, semi and anti joins, three tables), SERIALIZABLE remainder, other PostgreSQL majors, other frameworks (M9).

## Decisions in force
Owner and copyright: Sunbeamforce Limited (ADR 0018); Maven group `com.sunbeamforce`; licence Apache-2.0 with outside contributions under a CLA (ADR 0019); the name search is recorded in `docs/compat/name-search-2026-12-08.md`.

## Open
Mailbox `opensource@sunbeamforce.com`, DNS record for Maven Central, lawyer for the CLA, trademark and export notice, the GitHub organisation name (the POMs say `github.com/sunbeamforce/lethe`), the signing key, and the P5 approvals. Windows and macOS Intel are not claimed until their CI jobs have run.

History of earlier status lines: the maintainers' status log (not in this repository).
