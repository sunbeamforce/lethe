# Checkpoint F: more types (M2f), measured 2026-12-06

Same machine as earlier checkpoints, loaded by other work; oracle PostgreSQL 16.16.

| Item | Corpus (statements) | Result |
|---|---|---|
| 1 `bit`, `varbit` | `bit-strings` (41) | identical |
| 2 `timetz` | `timetz` (38) | identical |
| 3 `money` | `money` (31) | identical |
| 4 `pg_lsn`, `xid`, `xid8`, `pg_snapshot`, `txid_snapshot`, `regtype`, `regnamespace`, `regrole`, `regproc`, `regprocedure`, `regoper`, `regoperator` | `system-id-types` (70) | identical |
| 5 geometric types | `geometric-types` (44) | identical |
| 6 `xml` | `xml` (53) | identical |

277 new corpus statements. Whole project: synthetic cases 77 of 78 (the last needs `SERIALIZABLE`, M7), scripts 184 (0 differ), lock matrix 296, shadow run 1,094, public scripts 0 of 8 diverge, metadata calls 0 differ.

Migration evidence (31 Postgres-dialect histories, 15 projects): statements 8,433; both accept 7,305 (86.6%); Lethe gaps 17 (+ 52 cascades); both reject 1,056; Lethe more lenient 3. Unchanged from checkpoint E as far as the gaps go, as none of the evidence statements use these types. The three lenient statements are `CREATE FUNCTION ... LANGUAGE SQL` (two in `apache/ranger`, one in `conductor-oss/conductor`): PostgreSQL checks SQL function bodies at creation, Lethe does not (candidate for M2g). A rerun that prints every lenient statement shows 2 more, a `CREATE ROLE` and a `CREATE TABLE`; they sit in histories that the sweep leaves out of its headline ("other dialect": the oracle accepts less than 40% of their statements), which is why the headline says 3. The `CREATE ROLE` is probably a leftover in the shared oracle cluster from an earlier run (roles are cluster-wide); the `CREATE TABLE` is not yet classified. Earlier sweeps showed 0 lenient; the likely reason is that Lethe used to fail those function statements for other reasons, but this has not been checked.

Performance, same load class (checkpoint C in brackets): cold start 15 ms (14); migrated clone plus first query 1.95 ms (1.81); primary-key lookup median 0.063 ms (0.096); update by key 0.09 ms (0.10); indexed filter 0.73 ms (0.67); one connection 26,038 operations per second (19,484); 16 connections 69,409 (69,733); heap at 50 databases 26 MB (25). Unchanged within noise.

Deviations (details in the working plan M2f-more-types (kept by the maintainers, not in this repository)): functions and operators have no catalog rows, so `regproc`, `regprocedure`, `regoper` and `regoperator` keep the name as written and do not check existence; `xmin`/`xmax`/`cmin` system columns, `pg_snapshot_xip`, `point[0]`, `box[0]`, `lseg[0]` and `line[0]` subscripts, 8 of the server's 14 geometric casts (box to lseg and point, circle to point and polygon, lseg to point, polygon to box, circle and point), `xmlexists`, `xmltable`, `query_to_xml` and DOCTYPE documents are not provided and fail loudly; `money` uses the fixed `en_US` format; `timetz(p)` columns do not round on storage; a few exotic `timetz` input spellings are refused.
