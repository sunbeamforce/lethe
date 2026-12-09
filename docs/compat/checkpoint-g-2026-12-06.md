# Checkpoint G: evidence-driven gap fixes (M2g), measured 2026-12-06

Same machine as earlier checkpoints, loaded by other work; oracle PostgreSQL 16.16. Plan: the working plan M2g-gap-fixes (kept by the maintainers, not in this repository) (revision 8).

## Corpora

| Item | Corpus (statements) | Result |
|---|---|---|
| 1 quick fixes: `to_timestamp` short input, `pg_sequences`, `pg_available_extensions`, `regclass` folding, identity options, type length limits | `evidence-quick-fixes` (186) | identical |
| 1b typed settings registry, `ALTER ROLE/DATABASE/SYSTEM SET` | `settings` (179) | identical |
| 2 renames with dependent views | `rename-and-dependents` (134) | identical |
| 3 polymorphic types and `VARIADIC` | `polymorphic-functions` (85) | identical |
| 4 `LANGUAGE sql` body and result checks | `function-body-checks` (99) | identical |
| 5 grouped `ORDER BY` alias, CTEs in subqueries, named column constraints, `jsonb_to_tsvector` | `evidence-medium-fixes` (88) | identical |
| 5 follow-up: views that read a replaced view | `view-replacement` (36) | identical |
| 7 `xmlexists`, `XMLTABLE`, geometric subscripts and casts | `xml-tables-and-geometry` (58) | identical |
| round 2 from the held-out projects | `heldout-fixes` (46) | identical |

912 new corpus statements. Whole project: synthetic cases 86 of 87 (the last needs `SERIALIZABLE`, M7), scripts 184 (0 differ), lock matrix 296, shadow run 1,094, public scripts 0 of 8 diverge, metadata calls 0 differ.

## Migration evidence

| | Statements | Both accept | Lethe gaps (+ cascades) | Lethe more lenient |
|---|---|---|---|---|
| Checkpoint F, 15 projects | 8,433 | 7,305 | 17 (+ 52) | 3 |
| After M2g, the same 15 projects | 8,429 | 7,373 | **0 (+ 0)** | **0** |
| Held-out, 7 projects not used to choose any fix, first run | 2,177 | 1,207 | 26 (+ 23) | 0 |
| Held-out after round 2 | 2,177 | 1,222 | 17 (+ 17) | 0 |

(The sweep leaves out histories where the oracle accepts under 40% of the statements, as written for another dialect; one history moved across that line between runs, so the totals differ by a few statements.)

The held-out projects are seven public projects with PostgreSQL migrations, fetched on 2026-12-06 for this check (their names are kept out of the repo, as `CLAUDE.md` asks). The original 15 were used to pick the fixes, so their 0 gaps show that the fixes work, not that coverage is complete; the held-out run is the honest measure: about 1 in 130 statements still fails for a reason not in the first set. What is left there, in order: temporary tables (13 statements and 14 cascades), `CREATE CONSTRAINT TRIGGER` (2), and a handful of single statements that follow from those.

## Performance (same load class; checkpoint F in brackets)

Cold start 11 ms (15); applying the public schemas 6.2 ms; migrated clone plus first query 1.64 ms (1.95); primary-key lookup 0.067 ms (0.063); update by key 0.09 ms (0.09); indexed filter 0.67 ms (0.73); one connection 26,033 operations per second (26,038); 16 connections 98,055 (69,409); heap at 50 databases 26 MB (26). Unchanged within noise.

## Bugs found by the evidence rather than by the plan

`ORDER BY` on an output alias failed in every grouped query; a replaced view left the views over it attached to the old object (so `DROP VIEW ... CASCADE` missed them); a CTE or derived table in a subquery could not see the outer query's columns; column-level `CONSTRAINT name PRIMARY KEY` lost its name; `to_timestamp` rejected input shorter than its format; configuration parameters were untyped strings (bad values and unchangeable parameters accepted, `pg_settings` nearly empty).

## Deviations

`pg_get_viewdef` and `pg_views.definition` do not exist; `pg_proc` has no rows for user functions; several `OUT` parameters, table row types (`returns ft`) and temporary tables are refused; `DEFAULT` in `XMLNAMESPACES` is refused as in the server; the 12-point polygons made from a circle can differ from the server in the last digit of a coordinate; a `timestamp` column referencing a `date` key is refused; text is always ordered bytewise whatever the collation named; a constant sequence name is looked up when the call runs (in function bodies at analysis); `ts_headline` on a json document is not provided. Per-item deviations are in the plan.
