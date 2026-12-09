# Checkpoint D: function and expression breadth (M2d), measured 2026-12-05

Same development machine as checkpoints A to C, loaded by other work (load average 6 to 13); timings are indicative only. The oracle is PostgreSQL 16.16.

## 1. What M2d added (each item with a corpus run against PostgreSQL first)

| Item | Corpus (statements) | Result |
|---|---|---|
| 1 Math functions and operators | `math-functions` (58) | identical |
| 2 Strings, bytea, dates, named arguments, regexp set functions, `to_number`, `OVERLAPS` | `strings-bytea-dates` (75) | identical |
| 3 Arrays: dimensions and lower bounds, `@> <@ && \|\|`, slices, ANY with LIKE | `arrays` (106) | identical |
| 4 Row values, composite types, whole-row references, JSON of rows, field assignment, composite PL/pgSQL variables | `row-values` (122) | identical |
| 5 Statistical, regression and ordered-set aggregates, `GROUP BY` alias | `aggregates` (94) | identical |
| 6 `GROUPING SETS`, `ROLLUP`, `CUBE`, `GROUPING()` | `grouping-sets` (32) | identical |
| 7 `WITH ORDINALITY`, `ROWS FROM`, `FOR UPDATE` through subqueries, `TABLESAMPLE` | `from-forms` (61) | identical |
| 8 System and catalog helpers, `COLLATE`, settings | `system-helpers` (44) | identical |

592 new statements, all compared one by one with the server (result sets, update counts, SQLSTATE).

## 2. State of the whole project

| Check | Result |
|---|---|
| Synthetic SQL cases | 65 of 66 match; the last is `SERIALIZABLE` (M7) |
| Multi-session scripts / lock matrix / public scripts / metadata / shadow run | 179 / 296 / 8 / all / 1,094 statements: 0 differ |
| Stemmer, COPY | 0 of 33,856 words, 0 of 26 cases differ |
| Migration-script evidence (8,433 statements) | both accept 7,304 (**86.6%**); real gaps **18** (27 at checkpoint C, 468 at the start of M2.5) |
| Performance against checkpoint C (same load) | unchanged: key lookup 0.092 to 0.097 ms (0.096 to 0.104), update 0.10 ms, one connection 24 to 25 thousand statements per second |

## 3. Deviations recorded in the plan (M2d section)
`timetz` and bit strings are not types; `timestamp(p)` rounds on casts but not in columns; table row types are anonymous; `TABLESAMPLE` picks different rows from PostgreSQL for 0 < p < 100; element/slice assignment in multi-dimensional arrays and slices is refused; `random()` after `setseed` does not reproduce PostgreSQL's sequence; no `pg_get_viewdef`, `pg_current_wal_lsn`, `xid`, `current_query()`.

## 4. What the last probes still show missing
The evidence sweep's remaining 18 gaps: configuration parameters read by a few projects, `to_date`/`to_timestamp` error texts, `jsonb_to_tsvector`, exclusion constraints, a few `ALTER TABLE` forms, `ALTER COLUMN SET cycle`. Larger, not yet planned: range and multirange types, `xml`, `hstore`/`ltree`/`citext`, geometric types, `SERIALIZABLE` (M7), `jsonpath`.
