# Synthetic features: zonky-default vs oracle (2 of 33 cases diverge)

Statements by ADR 0005 rule: rule 2: 4 statements in 2 cases

## advisory-locks: same
## alter-table-forms: same
## arrays: same
## boolean-and-casts: same
## case-and-text-compare: DIVERGES (2 of 7 statements)
- stmt 3 `select s from tc order by s` [2: result differs]
  - oracle: rows(1 cols, 5 rows) [[Apple], [Banana], [apple], [apple2]]
  - target: rows(1 cols, 5 rows) [[apple], [Apple], [apple2], [Banana]]
- stmt 4 `select 'a' < 'B', 'a' = 'A', 'abc' < 'abd'` [2: result differs]
  - oracle: rows(3 cols, 1 rows) [[false, false, true]]
  - target: rows(3 cols, 1 rows) [[true, false, true]]
## check-and-not-null: same
## copy-and-sequences: same
## distinct-on: same
## do-block-plpgsql: same
## fk-deferrable-cascade: same
## for-update-skip-locked: same
## generate-series: same
## generated-columns: same
## identity-and-serial: same
## ilike-and-regex: same
## interval-arithmetic: same
## jsonb-operators: same
## lateral-join: same
## like-escape-and-wildcards: same
## mixed-case-identifiers: same
## null-ordering-and-sort: DIVERGES (2 of 7 statements)
- stmt 6 `select s from n order by s` [2: result differs]
  - oracle: rows(1 cols, 5 rows) [[B], [a], [b], [c]]
  - target: rows(1 cols, 5 rows) [[a], [b], [B], [c]]
- stmt 7 `select s from n order by s desc nulls last` [2: result differs]
  - oracle: rows(1 cols, 5 rows) [[c], [b], [a], [B]]
  - target: rows(1 cols, 5 rows) [[c], [B], [b], [a]]
## numeric-and-integers: same
## on-conflict-do-update: same
## partial-unique-index: same
## recursive-cte: same
## returning: same
## string-functions: same
## timestamptz-and-zone: same
## transaction-time-and-isolation: same
## truncate-restart-identity: same
## update-from-delete-using: same
## varchar-length: same
## window-functions: same
