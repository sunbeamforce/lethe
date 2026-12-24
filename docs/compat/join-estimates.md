# What PostgreSQL 16 prints for anti joins: measured rules and the NOT EXISTS plan (plan M7c)

Everything here was measured on PostgreSQL 16.16 (`tools/explain-fit/measure.py`, `tools/explain-fit/anti_rows.py`, data in
`tools/explain-fit/data/`); no planner source was read. Since stage H3a-narrow Lethe prints one shape of anti join (below); `EXISTS`, `IN` and every other `NOT EXISTS` stay refused by name.

## Settled

* The statistics the estimates read (`pg_stats`, `relpages`, `reltuples`) are identical in Lethe for tables up to 30,000 rows (corpus `explain-stats`).
  Above that the server samples and its numbers vary between runs, so EXPLAIN refuses such tables.
* A `Hash Anti Join` total is the inner scan and hash build (startup = inner pages + 0.0225 x inner rows), the outer scan (pages + 0.01 x rows), then
  `0.0025 x O` for hashing the outer key, `0.0025 x (a x M + 0.05 x (O - M))` for the qualifier and `0.01 x output rows`, with `O` the outer rows, `M = rint(O x matched)` the
  matched outer rows and `a = 0.5 x rint(I x b x 2 / (m + 1))` (`b` the frequency of the most common inner key or `1 / nd`, `m` the average inner matches per key). The unmatched
  coefficient 0.05 is constant across inner sizes 300 to 2,000 and 50 to 500 distinct keys.
* The jumps of about 1.0 every 225 outer rows seen in the total are the page count of the outer scan, not part of the join.
* The output rows are `O x (1 - matched)` where `matched` comes from the most-common-value lists of both key columns: outer values found in the inner list count in full (a
  non-matching value counts nothing); the remaining outer mass is matched in proportion `(nd_inner - n_matched) / (nd_outer - n_matched)`; without an inner list all outer common values
  match when there are no more of them than `nd_inner`. This reproduced every non-unique-inner point of 288 random designs.
* The server stores frequencies and `n_distinct` as 4-byte floats; a model has to use them so, or a value that is exactly 1.5 rounds the wrong way. Where a rounding sits on such a tie
  (inner rows x frequency x 2 / (matches + 1) = k + 0.5), the server's choice is decided by float noise: such cases have to be refused, not predicted.

## Result of the refusal rules (2026-12-24, six seeds, about 480 random designs)

When the model refuses (a) a total within 0.08 of a hundredth of a printing boundary, (b) a rounding tie in `a` (`2 I b / (m + 1)` within 0.001 of k + 0.5), (c) a point where the average-matches and the
join-selectivity estimates of `m` round `a` differently, and (d) a unique inner key, the 130 non-unique, null-free designs it still prints are **all exact to the cent (0 wrong)**; with null outer keys 93 are tested
and 2 are wrong (2%), a unique inner key 3 of 6. Roughly half of the plain designs are refused by these rules.

## Fresh seeds (31 to 36, drawn after the refusal rules were fixed)

Non-unique inner, no nulls: 171 printed, 1 wrong (0.6%); null outer keys: 150 printed, 0 wrong (2 of 243 over both seed sets); unique inner: 9 printed, 5 wrong. The one plain miss is an outer key set that lies wholly
outside the inner list while the estimate says everything matches (`I=1500, nd=130, O=150`, total off by 0.19): the implementation will refuse an estimate that saturates without any matched common value.

## Plans the server picks (120 random designs)

`Hash Anti Join` 66%, `Hash Right Anti Join` 26% (small outer), `Nested Loop Anti Join` with an index on the inner key 7%, `Merge Right Anti Join` 2%. The right form hashes the outer rows
(startup = outer pages + 0.0225 x outer rows, exact) and its run cost per inner row is about `0.00125 + 0.01 x O / nd_inner` for distinct outer keys (not a full model yet): exact printing of `Hash Anti Join` needs it,
because the choice between the two is a cost comparison.

## Not settled

* A unique inner key (the row estimate and the matched coefficient differ) and outer keys with nulls (2% wrong after the refusals) are not understood and stay refused.
* `Hash Right Anti Join`, the semi forms (the server turns `EXISTS` into an inner join over a unique-ified inner side with a `HashAggregate`), nested loop anti joins with an index probe, and the same
  row estimate for ordinary inner and left joins have not been measured yet.
* The choice among hash, merge and nested loop plans is a comparison of these costs; a model with a residual of this size would print the wrong plan in close calls.

## Decision rule (plan M7c)

EXPLAIN prints a plan only when it is exact. With the residual above, semi and anti joins stay refused by name until the open regimes are measured and the held-out silent-error rate is at or
below 2% of printed plans.

## What EXPLAIN prints (stage H3a-narrow, 2026-12-24; PostgreSQL 16 to 18)

`explain [(costs off)] select * from o where not exists (select 1 from i where i.ref = o.k)` over two plain, analysed tables of at most 30,000 rows is printed as `Hash Anti Join` with the `Hash Cond`, the
outer `Seq Scan` and the `Hash` over the inner `Seq Scan`, when ALL of these hold; otherwise it is refused by name (`EXPLAIN of a NOT EXISTS join ... is not supported yet`):
no nulls in the outer key; the inner key is not unique and has no index; neither table is partitioned, inherited, temporary or has row security; no planner method is switched off; the outer side has more than
130 rows and the cost is below 0.6 times an approximate cost of the `Hash Right Anti Join` the server prefers for small outer sides; no rounding tie (the matches per row and the matched rows), and no total within
0.08 of a hundredth of a printing boundary; the estimate does not saturate without a matched common value. Switch off with `-Dlethe.explain.anti=false`. PostgreSQL 19 refuses (not measured). The whole gate below was run against the servers of 16.16, 17.12 and 18.7 with refusals counted as refusals: the same 70 and 158 statements are printed and every one is identical on all three.

Gate (held out, none of it used to fit a rule): corpus `explain-anti-gate`, seed 777: 240 `NOT EXISTS` queries, 70 printed, **0 different from the server**, 170 refused; seed 888 with construct probes (aliases,
schema names, a view, a temporary table, a row-security table, a partitioned table, `EXISTS`, `IN`, filters, `count(*)`, `ORDER BY`, `LIMIT`, `EXPLAIN ANALYZE`, a second subquery): 260 statements, 158 printed or
accepted unchanged, **0 different**, 102 refused. The printed statements are kept as the synthetic corpora `planner-anti-hash-1` and `-2` (identical on 16; refused-by-name accepted on 17 to 19).
