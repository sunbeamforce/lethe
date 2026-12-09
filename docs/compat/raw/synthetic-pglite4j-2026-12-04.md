# Synthetic features: pglite4j vs oracle (32 of 33 cases diverge)

Statements by ADR 0005 rule: rule 1: 4 statements in 1 cases, rule harness error: 31 statements in 0 cases

## advisory-locks: same
## alter-table-forms: DIVERGES (4 of 11 statements)
- stmt 8 `alter table at drop constraint ck` [1: oracle accepts, target rejects]
  - oracle: count 0
  - target: error 24000: ERROR: cannot drop active portal ""
- stmt 9 `insert into at values (3, 500, 1)` [1: oracle accepts, target rejects]
  - oracle: count 1
  - target: error 24000: ERROR: cannot drop active portal ""
- stmt 10 `alter table at rename to at2` [1: oracle accepts, target rejects]
  - oracle: count 0
  - target: error 24000: ERROR: cannot drop active portal ""
- stmt 11 `select id, v, ww from at2 order by id` [1: oracle accepts, target rejects]
  - oracle: rows(3 cols, 3 rows) [[1, 10, 7], [2, 20, 7], [3, 500, 1]]
  - target: error 42P01: ERROR: relation "at2" does not exist
## arrays: DIVERGES (1 of 0 statements)
- stmt 0 `(harness)` [harness error]
  - oracle: 
  - target: org.postgresql.util.PSQLException: ERROR: cannot drop active portal ""
## boolean-and-casts: DIVERGES (1 of 0 statements)
- stmt 0 `(harness)` [harness error]
  - oracle: 
  - target: org.postgresql.util.PSQLException: ERROR: cannot drop active portal ""
## case-and-text-compare: DIVERGES (1 of 0 statements)
- stmt 0 `(harness)` [harness error]
  - oracle: 
  - target: org.postgresql.util.PSQLException: ERROR: cannot drop active portal ""
## check-and-not-null: DIVERGES (1 of 0 statements)
- stmt 0 `(harness)` [harness error]
  - oracle: 
  - target: org.postgresql.util.PSQLException: ERROR: cannot drop active portal ""
## copy-and-sequences: DIVERGES (1 of 0 statements)
- stmt 0 `(harness)` [harness error]
  - oracle: 
  - target: org.postgresql.util.PSQLException: ERROR: cannot drop active portal ""
## distinct-on: DIVERGES (1 of 0 statements)
- stmt 0 `(harness)` [harness error]
  - oracle: 
  - target: org.postgresql.util.PSQLException: ERROR: cannot drop active portal ""
## do-block-plpgsql: DIVERGES (1 of 0 statements)
- stmt 0 `(harness)` [harness error]
  - oracle: 
  - target: org.postgresql.util.PSQLException: ERROR: cannot drop active portal ""
## fk-deferrable-cascade: DIVERGES (1 of 0 statements)
- stmt 0 `(harness)` [harness error]
  - oracle: 
  - target: org.postgresql.util.PSQLException: ERROR: cannot drop active portal ""
## for-update-skip-locked: DIVERGES (1 of 0 statements)
- stmt 0 `(harness)` [harness error]
  - oracle: 
  - target: org.postgresql.util.PSQLException: ERROR: cannot drop active portal ""
## generate-series: DIVERGES (1 of 0 statements)
- stmt 0 `(harness)` [harness error]
  - oracle: 
  - target: org.postgresql.util.PSQLException: ERROR: cannot drop active portal ""
## generated-columns: DIVERGES (1 of 0 statements)
- stmt 0 `(harness)` [harness error]
  - oracle: 
  - target: org.postgresql.util.PSQLException: ERROR: cannot drop active portal ""
## identity-and-serial: DIVERGES (1 of 0 statements)
- stmt 0 `(harness)` [harness error]
  - oracle: 
  - target: org.postgresql.util.PSQLException: ERROR: cannot drop active portal ""
## ilike-and-regex: DIVERGES (1 of 0 statements)
- stmt 0 `(harness)` [harness error]
  - oracle: 
  - target: org.postgresql.util.PSQLException: ERROR: cannot drop active portal ""
## interval-arithmetic: DIVERGES (1 of 0 statements)
- stmt 0 `(harness)` [harness error]
  - oracle: 
  - target: org.postgresql.util.PSQLException: ERROR: cannot drop active portal ""
## jsonb-operators: DIVERGES (1 of 0 statements)
- stmt 0 `(harness)` [harness error]
  - oracle: 
  - target: org.postgresql.util.PSQLException: ERROR: cannot drop active portal ""
## lateral-join: DIVERGES (1 of 0 statements)
- stmt 0 `(harness)` [harness error]
  - oracle: 
  - target: org.postgresql.util.PSQLException: ERROR: cannot drop active portal ""
## like-escape-and-wildcards: DIVERGES (1 of 0 statements)
- stmt 0 `(harness)` [harness error]
  - oracle: 
  - target: org.postgresql.util.PSQLException: ERROR: cannot drop active portal ""
## mixed-case-identifiers: DIVERGES (1 of 0 statements)
- stmt 0 `(harness)` [harness error]
  - oracle: 
  - target: org.postgresql.util.PSQLException: ERROR: cannot drop active portal ""
## null-ordering-and-sort: DIVERGES (1 of 0 statements)
- stmt 0 `(harness)` [harness error]
  - oracle: 
  - target: org.postgresql.util.PSQLException: ERROR: cannot drop active portal ""
## numeric-and-integers: DIVERGES (1 of 0 statements)
- stmt 0 `(harness)` [harness error]
  - oracle: 
  - target: org.postgresql.util.PSQLException: ERROR: cannot drop active portal ""
## on-conflict-do-update: DIVERGES (1 of 0 statements)
- stmt 0 `(harness)` [harness error]
  - oracle: 
  - target: org.postgresql.util.PSQLException: ERROR: cannot drop active portal ""
## partial-unique-index: DIVERGES (1 of 0 statements)
- stmt 0 `(harness)` [harness error]
  - oracle: 
  - target: org.postgresql.util.PSQLException: ERROR: cannot drop active portal ""
## recursive-cte: DIVERGES (1 of 0 statements)
- stmt 0 `(harness)` [harness error]
  - oracle: 
  - target: org.postgresql.util.PSQLException: ERROR: cannot drop active portal ""
## returning: DIVERGES (1 of 0 statements)
- stmt 0 `(harness)` [harness error]
  - oracle: 
  - target: org.postgresql.util.PSQLException: ERROR: cannot drop active portal ""
## string-functions: DIVERGES (1 of 0 statements)
- stmt 0 `(harness)` [harness error]
  - oracle: 
  - target: org.postgresql.util.PSQLException: ERROR: cannot drop active portal ""
## timestamptz-and-zone: DIVERGES (1 of 0 statements)
- stmt 0 `(harness)` [harness error]
  - oracle: 
  - target: org.postgresql.util.PSQLException: ERROR: cannot drop active portal ""
## transaction-time-and-isolation: DIVERGES (1 of 0 statements)
- stmt 0 `(harness)` [harness error]
  - oracle: 
  - target: org.postgresql.util.PSQLException: ERROR: cannot drop active portal ""
## truncate-restart-identity: DIVERGES (1 of 0 statements)
- stmt 0 `(harness)` [harness error]
  - oracle: 
  - target: org.postgresql.util.PSQLException: ERROR: cannot drop active portal ""
## update-from-delete-using: DIVERGES (1 of 0 statements)
- stmt 0 `(harness)` [harness error]
  - oracle: 
  - target: org.postgresql.util.PSQLException: ERROR: cannot drop active portal ""
## varchar-length: DIVERGES (1 of 0 statements)
- stmt 0 `(harness)` [harness error]
  - oracle: 
  - target: org.postgresql.util.PSQLException: ERROR: cannot drop active portal ""
## window-functions: DIVERGES (1 of 0 statements)
- stmt 0 `(harness)` [harness error]
  - oracle: 
  - target: org.postgresql.util.PSQLException: ERROR: cannot drop active portal ""
