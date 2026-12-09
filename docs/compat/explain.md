# EXPLAIN in Lethe (M7b stages 0 and 0b, 2026-12-08)

Lethe prints the plan PostgreSQL 16 would print for **single-table** `SELECT`, `UPDATE`, `DELETE` and `INSERT ... SELECT`, as far as its planner model is verified against the real server. Anything it cannot print exactly is **refused** with SQLSTATE 0A000 and a message naming the construct (`EXPLAIN of CASE is not supported yet`), never printed wrong in silence.

## Refused (0A000)

* any join except a two-table inner join (see below), sub-selects and `EXISTS`/`IN (select ...)`, `WITH`, `VALUES`, `SELECT` without `FROM`;
* `= ANY (array)`, `<> ALL`, `CASE`, row comparisons, functions other than `lower`, `upper`, `abs`, `length`, window functions, `NOT` of anything but a comparison or `IS NULL` (those are folded the way the server prints them);
* `FOR UPDATE` and `FOR SHARE`, `OFFSET` without `LIMIT`, `DISTINCT ON`, `DISTINCT` other than of one column of a whole table, `GROUP BY` of anything but a column;
* conditions that repeat, contradict or imply each other on one column (the server simplifies them), conditions that mention no column (the server prints a `One-Time Filter`), `IS NULL` on a `NOT NULL` column, `min`/`max` with a `WHERE`;
* `UPDATE ... FROM`, `DELETE ... USING`, `TABLESAMPLE`, views, partitioned tables and partitions, tables with row level security, query parameters (`$1`, the server prints the bound value);
* options `VERBOSE`, `FORMAT json|yaml|xml` and any option Lethe does not know.

`-Dlethe.explain=approximate` switches the check off: the old best-effort output comes back, with a NOTICE `EXPLAIN output is approximate`. Use it only when a test merely needs `EXPLAIN` to run.

## EXPLAIN ANALYZE

The statement **runs**, as on the server: an `UPDATE`, `DELETE` or `INSERT` takes effect in the current transaction. The top node (and the scan under `Update on`/`Delete on`) gets `(actual time=... rows=N loops=1)` and the plan ends with `Planning Time` and `Execution Time` (real milliseconds). Inner nodes carry no actual figures, no `Rows Removed by Filter`, no buffers: do not assert on those.

## How accurate it is (against PostgreSQL 16.16)

Each query ends as identical, refused, or silently different:

| Query set | Identical | Refused | Silently different |
|---|---|---|---|
| 34 ordinary single-table queries, before the guard | 22 | 0 | 12 |
| same, after | 23 | 11 | 0 |
| 58 outer, semi, anti, 3-table joins, before / after | 0 / 0 | 34 / 58 | 24 / 0 |
| 92 generated single-table queries (tuned against) | 61 | 30 | 1 |
| 126 fresh queries, then tuned against | 97 | 24 | 5 (3 of them only error text) |
| 140 untouched queries, first run | 101 | 24 | 15 (10.7%) |
| same 140 after rendering fixes (no longer held out) | 109 | 24 | 7 |

**Round 2 (same day, "push silent-wrong lower").** Cost-model fits: conditions on later index columns are `Index Cond` (only the leading equality columns bound the index read, the heap is visited for every row all index conditions pass); `IS NOT NULL` is an index condition; `BitmapAnd` of several indexes; the number of groups after a filter (`n * (1 - ((T - R) / T) ^ (T / n))`) and the ordered aggregate kept on a 1% cost tie; numeric and floating point keys are not deduplicated in index size; index-only scans consider columns inside aggregates; conditions in an index are listed in query order with derived `col = const` last, `Filter` lines cheapest first. New refusals: `LIKE` together with other conditions on the same column, `GROUP BY` of a fixed column.

| Query set (all single-table, `COSTS OFF`) | Identical | Refused | Silently different |
|---|---|---|---|
| **280 untouched queries on three tables never used before** | 214 | 64 | **2 (0.7%)** |
| 274 queries on tables used while fitting (partly tuned) | 217 | 51 | 6 (2.2%) |
| 293 queries, fitted against | 220 | 68 | 5 (1.7%) |
| 140 and 126 earlier sets, fitted against | 113 / 97 | 25 / 25 | 2 / 4 (3 of the 4 differ only in error text) |

The untouched-set figure, **0.7% silently different against a 2% target**, is the one that counts; about a quarter of the queries are refused. What remains are rare cost ties (a seq scan versus a full index scan on contradictory conditions, `OR` of an equality and a prefix `LIKE`). Joins are still refused.

Search for test-side use of `EXPLAIN` in the permissively licensed evidence projects (38 repositories, GitHub code search by keyword): the matches are prose (the English word), documentation and operations notes; no automated test asserting on SQL `EXPLAIN` output was found. The search is by keyword, so it is evidence of absence only to that precision.

## Joins (M7b stage 1a, 2026-12-08)

Two-table **inner, LEFT and RIGHT joins on one column equality** are printed (outer joins: see the next section); FULL joins, semi and anti joins (`EXISTS`, `IN (select ...)`), three or more tables, `USING`, non-equality or expression join conditions are refused. Of the two-table joins, Lethe prints a plan only when it is sure enough of it:

* **Close call:** the best plan and a different one cost within 2% of each other (or, for the two orders of a hash join, within 50%): refused. The two orders of a merge join are not a close call: the written first table stays the outer one unless the other order is more than 10% cheaper, and an input that needs a sort goes on the inner side (measured on the server).
* **Memoize:** a nested loop probing an index for outer keys that repeat is cached by the server (`Memoize`, not modelled): refused when that variant could be as cheap as the chosen plan.
* A nested loop over an unindexed inner scan (the server prints a `Join Filter` and often a `Materialize`): refused.

Index probes inside a nested loop are charged their share of the pages cached between probes (the cost the server shows for a parameterised scan), and the `Recheck Cond` of a probing bitmap scan prints the join clause as written.

| Two-table inner joins, `COSTS OFF` | Identical | Refused | Silently different |
|---|---|---|---|
| 122 queries on tables never used for fitting | 58 | 64 | **0** |
| 117 queries on tables used while fitting | 64 | 50 | 3 (2.6%) |
| the same set before stage 1a | 72 | 13 | 32 (27%) |

About half the joins are refused; every refusal is a case where a plan Lethe could print would have been a guess. Joins that matched the server before stage 1a but are now refused are listed in `explain-join-known-gaps.md`.

## Fourth pass: expression types and close calls (2026-12-08)

A probe of 72 hand-written expressions and clauses (JSON and array operators, dates, float and timestamp constants, casts, `NOT IN`, `NULLS FIRST`, `COALESCE`, `OR`, several aggregates, `min`/`max` pairs, set operations, subqueries) found 13 silently different plans (18%) that the generated sets never touched. The guard is now type-aware and refuses: comparisons of a column with a constant unless the types are integer/integer, text/string, date/string, boolean/boolean, numeric/number; casts other than `column::text`; unary operators; arithmetic other than on integers; `NOT IN` lists; `COALESCE` and `IS DISTINCT FROM`; explicit `NULLS FIRST|LAST`; several aggregates when one is `min` or `max`. A top-level scan whose chosen access path has a different method within 10% of its cost is refused too (`-Dlethe.explain.scanmargin`).

| Query set | Identical | Refused | Silently different |
|---|---|---|---|
| 72 hand-written expressions and clauses | 14 | 57 | 1 |
| 23 statement forms (views, partitions, `UPDATE ... FROM`, ...) | 8 | 15 | 0 |
| 274 / 293 / 280 / 140 generated single-table queries | 180 / 187 / 171 / 100 | 91 / 105 / 108 / 38 | 3 / 1 / 1 / 2 |
| two-table joins, 122 untouched / 117 fitted | 58 / 64 | 64 / 50 | 0 / 3 |

Overall under 1% silently different on generated queries (7 of about 800) and 1 of 72 on the hand-written set, at the price of refusing a large share (35% to 80% depending on the set). A refused plan is a case where Lethe cannot be sure; `-Dlethe.explain=approximate` brings the best effort back.

## Outer joins (M7b stage 2, 2026-12-08)

`LEFT [OUTER] JOIN` and `RIGHT [OUTER] JOIN` on one equality are printed the way the server plans them: a RIGHT join is planned as a LEFT join of the swapped tables, the node name follows which table is hashed (`Hash Left Join` when the other table is hashed, `Hash Right Join` when the preserved one is), merge joins are `Merge Left Join` or `Merge Right Join`, nested loops only `Nested Loop Left Join` with the preserved table outside. A left join to a unique key whose table is not used anywhere (the select list, `count(*)`, `WHERE`) is **removed**: the plan is the scan of the preserved table alone, as on the server (including when an `ON` condition restricts the removed table).

Conditions: an `ON` condition on the null-extended table moves into its scan, a `WHERE` condition on the preserved table moves into its scan. Refused: an `ON` condition on the preserved table (a `Join Filter` at the join), any `WHERE` condition on the null-extended table (the server turns the join into an inner join, or keeps it as a `Filter` on the join node), FULL joins, `USING`, `NATURAL`, an equality with a constant on a join column, three or more tables, an aggregate other than `count(*)` or an expression in the select list, a comparison of two columns of one table. Costs: a left join reads the whole preserved input, hash and merge joins charge their per-row output on the rows that find a partner.

| Outer joins, `COSTS OFF` | Identical | Refused | Silently different |
|---|---|---|---|
| 146 queries on three tables not used for fitting (aliases, `count(col)`, right joins) | 79 | 67 | 0 |
| 73 on tables used while fitting | 42 | 31 | 0 |
| 30 hand-written forms (removal, `IS NULL`, `ON` placement, self joins) | 14 | 15 | 1 (a `NATURAL` join, refused with an error from another layer) |

The same refusal rules as for inner joins apply (close calls, Memoize, hash orders within 50%).
