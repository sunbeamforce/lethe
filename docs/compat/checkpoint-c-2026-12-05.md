# Checkpoint C: the remaining SQL gaps (M2c), measured 2026-12-05

Same development machine as checkpoints A and B; the machine was loaded by other work (load average 6 to 14), so timings are indicative only. The comparison of performance with checkpoint B was repeated on the checkpoint B commit under the same load: identical (key lookup 0.096 to 0.104 ms on both).

## 1. What M2c added (each item with a corpus run against PostgreSQL 16.16 first)

| Item | Corpus | Result |
|---|---|---|
| `BEGIN ATOMIC` and `RETURN` function bodies | 37 statements | identical |
| `CREATE/ALTER/DROP DOMAIN` | 69 | identical |
| `COPY FROM STDIN` / `TO STDOUT` (text, CSV) | 26 cases through pgjdbc `CopyManager` plus the abort path | identical |
| Declarative partitioning (range, list, hash, sub-partitions, attach/detach, row movement) | 119 | identical |
| Cursors: SQL `DECLARE/FETCH/MOVE/CLOSE` and PL/pgSQL `refcursor` | 93 + 51 + pgjdbc `refcursor` as `ResultSet` | identical |
| Updatable views, `WITH CHECK OPTION`, `INSTEAD OF` triggers | 82 | identical |
| Text search (`tsvector`, `tsquery`, `to_tsvector` family, `@@`, ranking, headlines, `simple` and `english`) | 230 statements, and the stemmer on 33,856 words | identical (0 words differ) |
| Schemas (`CREATE/DROP SCHEMA`, `search_path`, `SET SCHEMA`), identity changes, `extract` on intervals and times, date-only timestamps, `date + time`, `array_to_json`, `to_regclass` | 90 | identical |

## 2. State of the whole project

| Check | Result |
|---|---|
| Synthetic SQL cases | 58 of 59 match; the last is `SERIALIZABLE` (M7) |
| Multi-session scripts / lock matrix / public scripts / metadata / shadow run | 179 / 296 / 8 / all / 1,094 statements: 0 differ |
| Real-client scenarios | 17 of 17 |
| Spring Boot samples (3.2 and 4.2) | 12 tests per line pass; also on PostgreSQL 16 |
| Migration-script evidence (8,433 statements) | both accept 7,295 (**86.5%**), real gaps **27** (468 at the start of M2.5; 258 at the last report) |

## 3. What the last probes still show missing (not in M2c; proposed as the next plan)

A broad function and expression probe against the oracle (about 50 statements of everyday SQL) found: math functions (`mod`, `div`, `power`, `sqrt`, trigonometry, `gcd`, `random`, ...), string/bit helpers, `make_date`/`make_interval`/`justify_*`/`date_bin`, array operators (`@>`, `<@`, `&&`, `||`) and `array_dims`/`array_fill`, `bytea` functions and `||`, aggregates (`bit_and`, `stddev`, `variance`, `corr`, `percentile_cont`, `mode`, `rank() within group`), `to_number`, `txid_current`/`pg_size_pretty` and similar catalog helpers, **row values** (`ROW(...)`, `(row).f1`, whole-row references such as `row_to_json(t)`, `json_agg(t)`, `to_jsonb(t)`), `GROUPING SETS`/`ROLLUP`/`CUBE`/`GROUPING()`, `WITH ORDINALITY`, `COLLATE`, `FOR UPDATE` on a subquery. Each is small to medium; together about three weeks.

## 4. Deviations recorded in the plan (M2c section)
No partition pruning and HASH placement differs from PostgreSQL; domain-typed expressions report their base type; cursors run their query at `DECLARE`; computed view columns cannot be referenced in writes through a view; text search covers only `simple` and `english`, headlines without `MaxFragments`, C-locale lower-casing; server files and `PROGRAM` for COPY are refused.
