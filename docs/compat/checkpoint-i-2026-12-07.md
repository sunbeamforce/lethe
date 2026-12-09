# Checkpoint I: row level security (DDL), roles that switch, stored-expression renames and four small gaps (M2i), 2026-12-07

Oracle PostgreSQL 16.16. Plan: the working plan M2i-row-level-security (kept by the maintainers, not in this repository) (revision 5, approved; the Part B plan is the working plan M2j-roles-and-privileges (kept by the maintainers, not in this repository), a draft).

## What is new

| Stage | Corpus (statements) | Result |
|---|---|---|
| 1 row level security DDL, policy analysis and dependencies, `pg_policy`, `pg_policies` | `row-level-security` (145) | identical |
| 2 role attributes, `current_user` and `session_user` that switch, `DROP ROLE` rules | `roles-and-switching` (84), 5 engine tests | identical |
| 3 `RENAME COLUMN` with stored expressions, function in `FROM` of a correlated subquery, `regcollation`, `regdictionary`, column collations | `rename-column-expressions` (58) | identical |
| 4 writes to temporary tables in read-only transactions | `readonly-temp-writes` (89) | identical |

376 new corpus statements. Whole project: synthetic cases 97 of 98 (the last needs `SERIALIZABLE`, M7), scripts 190, lock matrix 296, shadow run 1,094, public scripts 0 of 8 diverge, metadata calls 0 differ, all with 0 differences.

## Migration evidence

| Set | Statements | Both accept | Lethe gaps (+ cascades) | Lethe more lenient |
|---|---|---|---|---|
| 15 original projects | 8,429 | 7,373 | 0 (+ 0) | 0 |
| first held-out set, 7 projects (a training set since M2g) | 2,177 | 1,256 | 0 (+ 0) | 0 |
| second held-out set, 5 open-source projects (checkpoint H: 4,055 of 4,150 accepted, 61 gaps + 18 cascades) | 4,150 | **4,134 (99.6%)** | **0 (+ 0)** | 0 |
| **third held-out set**, never seen: 3 of 5 projects have a PostgreSQL history (the other two use another dialect and are skipped) | 312 | 302 | 0 (+ 0) | 0 |

The 57 row level security gaps, the 2 renames, the `regcollation` type and the correlated-function gap are gone from the second set, and with them all 18 cascades (confirmed on the real project, as the stage 0 probes predicted). The third set was chosen by the rule written into the plan before anything was fetched, with two conditions added (none of the 29 projects of the earlier sets; a declared licence of MIT, Apache-2.0, BSD-2/3-Clause or ISC read from the repository record first); it is small, so 0 gaps there says little by itself.

## What the evidence and two reviews changed during the milestone

* **Stage 0 found two things the plan had not known:** the `DO` blocks that build the policies need nothing but the RLS statements (a reduced copy of them is 34 statements identical), and the "CTE" gap is general: a set-returning function in the `FROM` of a correlated subquery could not read the outer query's columns.
* **A bug of M2h's own, found by the new corpus:** with a temporary schema present, `DROP FUNCTION` and other non-relation names defaulted into that schema and found nothing (functions and types never look there). Fixed in stage 1.
* **A mistaken belief of mine, found by the oracle in stage 4:** I had written that the server allows `CREATE TEMP TABLE` in a read-only transaction. It does not (25006); what it allows is *writing to an existing temporary table* (and `nextval` on a temporary sequence). Lethe now does exactly that, and also refuses a data-modifying `WITH` query that writes a permanent table in a read-only transaction (it did not). Checkpoint H's note about this is corrected.
* **A design cost found by the sweep in stage 5:** the loud refusal of `SET ROLE` to every non-superuser role broke one of the 15 real histories (Nakadi's migrations `SET ROLE` to an owner role they created and then run DDL). The refusal is now narrowed to the case where Lethe would answer wrongly, a role that is neither a superuser nor `BYPASSRLS` **while some table has row level security enabled**; everywhere else switching works and changes `current_user`.

## Performance

An interleaved A/B on the same machine under heavy shared load (load average 12 to 30), 10 pairs, end of M2h against this build. Medians: primary-key lookup 0.095 against 0.091 ms (+5%), one connection 23,400 against 24,000 operations per second (−3%), sixteen connections 80,500 against 88,400 (−9%, with a spread from 32,000 to 115,000 in either build; this build was at least as fast in 8 of the 10 pairs). No consistent difference; the criterion (within 10%) holds on the medians, narrowly on the last, and the noise is larger than the effect.

## Deviations

Policies are stored and not evaluated (every session is a superuser; `GRANT` and `REVOKE` are checked and ignored): see `docs/compat/roles-privileges-and-row-security.md` and the plan M2j. The text of `pg_policies.qual` and `with_check` is the server's deparse for the common shapes and the source text for the rest (subqueries, `BETWEEN`, `LIKE`, other typed constants); role oids differ from the server's; a session that switched to a plain role before row level security was enabled is not caught by the refusal; `pg_indexes.indexdef` of an expression index has one pair of parentheses less than the server's (existing); `regdictionary` knows `simple`, `english_stem` and `german_stem`; `MERGE` is not supported (found by a probe, listed for a later round); `COPY FROM` in a read-only transaction behaves as the server for temporary tables but the harness cannot compare it.
