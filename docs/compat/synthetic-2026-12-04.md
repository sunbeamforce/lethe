# Synthetic feature scripts: H2 vs real Postgres 16, 2026-12-04

Method: 33 scripts in `lethe-bench/corpus/synthetic/`, each run statement by statement on the oracle (Postgres 16.16 in Docker, `testcontainers-default`) and on each target, compared per ADR 0005 with the normalisation in `normalisation.md`. Raw reports: `docs/compat/raw/`. Informal run, single machine, not the controlled WP4 bake-off.

## Results
| Target | Cases diverging | Notes |
|---|---|---|
| Oracle vs itself (self-test) | 0 of 33 | the harness is deterministic |
| zonky 16.16 (native arm64) vs oracle | 2 of 33 | text sort order (`case-and-text-compare`, `null-ordering-and-sort`): the Docker image (Alpine, musl) sorts by byte order while zonky on macOS sorts linguistically, although both report `en_US.utf8` (see ADR 0008): the **noise floor between two real Postgres builds is about 6%** |
| **H2 2.5.252 (`MODE=PostgreSQL`)** vs oracle | **25 of 33 (76%)** | statements: 64 where H2 rejects what Postgres accepts, 17 result differences, 2 error-class differences, **1 where H2 silently accepts what Postgres rejects** |
| pglite4j 0.0.3 | not scorable | the instance becomes unusable after the first SQL error (see below) |

## H2, per case
| Case | H2 | Diverging statements | ADR 0005 rules |
|---|---|---|---|
| advisory-locks | diverges | 4 | 1 |
| alter-table-forms | same | 0 | - |
| arrays | diverges | 5 | 1 |
| boolean-and-casts | same | 0 | - |
| case-and-text-compare | same | 0 | - |
| check-and-not-null | same | 0 | - |
| copy-and-sequences | diverges | 2 | 1,2 |
| distinct-on | same | 0 | - |
| do-block-plpgsql | diverges | 4 | 1,2 |
| fk-deferrable-cascade | diverges | 6 | 1,3 |
| for-update-skip-locked | same | 0 | - |
| generate-series | diverges | 3 | 1 |
| generated-columns | diverges | 4 | 1 |
| identity-and-serial | diverges | 2 | 1,3 |
| ilike-and-regex | diverges | 2 | 1 |
| interval-arithmetic | diverges | 5 | 1,2 |
| jsonb-operators | diverges | 7 | 1,2 |
| lateral-join | diverges | 1 | 1 |
| like-escape-and-wildcards | same | 0 | - |
| mixed-case-identifiers | diverges | 1 | 2 |
| null-ordering-and-sort | diverges | 3 | 2 |
| numeric-and-integers | diverges | 2 | 2 |
| on-conflict-do-update | diverges | 3 | 1,2 |
| partial-unique-index | diverges | 3 | 1,2 |
| recursive-cte | diverges | 1 | 1 |
| returning | diverges | 4 | 1,2 |
| string-functions | diverges | 5 | 1 |
| timestamptz-and-zone | diverges | 9 | 1 |
| transaction-time-and-isolation | diverges | 3 | 1,2 |
| truncate-restart-identity | diverges | 2 | 1,2 |
| update-from-delete-using | diverges | 2 | 1,2 |
| varchar-length | same | 0 | - |
| window-functions | diverges | 1 | 2 |

## Reading, with caveats (this is not yet the Gate G0 verdict)
- **Numerically, criterion 3 is met on this group** (76% >> 15%), and most differences are hard: missing syntax or functions (`RETURNING`, `LATERAL`, `ON CONFLICT DO UPDATE`, partial indexes, `generate_series`, `split_part`, `md5`, `DO` blocks, advisory locks, `timestamptz` handling). The dangerous kind is the **silent** one: H2 rejects the partial unique index syntax, and when the index is skipped duplicate rows are accepted (`partial-unique-index`). H2 also orders NULLs and folds identifier case differently from Postgres.
- **Selection bias, stated plainly.** I wrote these scripts to probe Postgres-specific features. A high divergence rate says H2 lacks many Postgres features, not that a typical Spring Boot app breaks on H2. Many apps use few of them. The criterion therefore needs evidence of how often real applications use each feature: captured client traffic (Hibernate, Flyway, Liquibase), PetClinic and other public apps, and the demand evidence (WP9). Until then the synthetic result is necessary but not sufficient.
- Public Spring schema scripts (previous look) showed **no** divergence. Both statements are true: DDL basics are portable, Postgres-specific features are not.
- The harness normalisation of decimals (value, not scale) was added after the first H2 run; it did not change the case count (25 before and after).
- Several H2 gaps would also need a Postgres-specific *mode* fix in H2 itself; whether a purpose-built engine is the right remedy versus real Postgres (zonky, Testcontainers) is the question Gate G0 still has to answer on speed and footprint.

## pglite4j 0.0.3: unusable after the first error
Reproduced three ways (statements closed properly, `preferQueryMode=simple`, explicit transaction with rollback), on arm64 macOS, JDK 21: after any SQL error (a duplicate key insert), every later statement fails with `ERROR: cannot drop active portal ""`, including on a **new connection**, so the JVM-wide instance is poisoned. Any test that asserts a constraint violation and continues would break. Cause unknown; the project marks itself experimental and 0.0.3 is the latest release. Not yet reported upstream (a draft report would need your approval before sending). Consequence for the bake-off: pglite4j compatibility has to be measured with one JVM per script (or until fixed), and this limitation is itself a recorded result.
