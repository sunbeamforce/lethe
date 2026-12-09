# Review checkpoint A: locks and transaction semantics (M2.0-M2.4), measured 2026-12-05

Everything below ran on one development machine (load average about 3), indicative numbers, same JVM for Lethe and H2 where compared. The M2.4b evidence sweep (public migration scripts) is **not** part of this report: it needs the maintainer's approval to fetch them.

## 1. Correctness corpus (all identical to real PostgreSQL 16.16)

| Corpus | Size | Result |
|---|---|---|
| Multi-session scripts (`*.mscript`: row locks, deadlocks, advisory locks, LISTEN/NOTIFY, isolation, read-only, implicit transactions, DISCARD/RESET/SET scope, prepared-statement invalidation, cancel and timeouts, transactional CREATE) | 179 scripts | 0 differ, three consecutive runs |
| Generated lock-pair matrix (every row-lock mode against every other, with FKs) | 296 scripts | 0 differ |
| Synthetic SQL cases (in scope for G1, plus the new `lookup-and-join-paths` with 61 statements for index probes and hash joins) | 23 of 34 match; all 22 in-scope match | the other 11 are deferred to M2.5/M2.6/M2.7 as planned |
| Shadow run (client traffic replayed on real Postgres) | 1,094 statements | 0 differ |
| Client scenarios (Hibernate, Flyway, Liquibase, pgjdbc metadata) | 17 | 16 ok; `flyway/migrate-do-block` needs PL/pgSQL (M2.7) |

## 2. The 100,000-row measurement (and a contingency that triggered)

First run, before any planner work, 100,000-row table with a primary key:

| Operation | Lethe | H2 (PG mode) |
|---|---|---|
| Load 100k rows (batched, one transaction) | 400 ms | 204 ms |
| Primary-key lookup, median | **2.7 ms** | 0.021 ms |
| Update by primary key | **3.0 ms** | 0.03 ms |
| `select ... from m a join m b on a.id = b.id where a.id <= 2000` | **164 s** | 3 ms |
| Job-queue claim (`for update skip locked limit 1`) over 20k rows | 2.4 ms | 0.10 ms |

The key lookup scans the heap (no index scans) and an explicit `JOIN ... ON` was a nested loop: both failed any sensible criterion, so the **plan's contingency was applied** (about 1 week of work): `WHERE` conjuncts that pin a unique key (constants, parameters, outer columns; implicit casts only) read the key index instead of the heap, for `SELECT`, `UPDATE`, `DELETE` and `FOR UPDATE`; `JOIN ... ON` equalities between a left and a right expression become hash joins (inner, left, right, full, `USING`), other conditions are checked per candidate. The full `WHERE` is still applied afterwards, so a probe can only narrow, never change, an answer. Verified by 61 statements against Postgres 16 (types, NULLs, casts, composite keys, outer joins, key rewrites by UPDATE/DELETE).

After:

| Operation | Lethe | H2 (PG mode) |
|---|---|---|
| Primary-key lookup, median / p95 | **0.082 / 0.113 ms** | 0.021 / 0.033 ms |
| Update by primary key | **0.09 ms** | 0.03 ms |
| Same self join (2,000 rows of a 100k table) | **77 ms** | 3 ms |
| `count(*) where grp = 7` (scan, 100k rows) | 9.8 ms | 2.0 ms |
| `group by` over 100k rows | 12 ms | 6.8 ms |
| `order by ... limit 10` over 100k rows | 13.7 ms | 5.0 ms |
| Job-queue claim + complete, 20k rows | 1.6 ms | 0.10 ms |

Still slower than H2 by 3-5x on unindexed scans; all are single-digit to double-digit milliseconds at 100k rows, which a test database rarely sees (section 2b covers the indexed paths).

### 2b. Plain-index scans, join pushdown and index joins (built after the maintainer chose "build them now")

Plain (non-unique) `CREATE INDEX` indexes are now real equality indexes (kept on insert, rebuilt on `ALTER ... TYPE`, pruned by the cleanup, copied by templates); one probe serves unique and plain indexes, picks the best index whose columns are all pinned by `col = value` or `col IN (...)` conjuncts, and prefers unique ones. `WHERE` conjuncts that name one table are applied while that table is read inside a join (only on the preserved side of outer joins), so they can use an index too, and a small left side joins an indexed right table by probing the index per row instead of hashing the whole table. Range scans and ordered index reads are **not** built (a `BETWEEN`/`<` filter still reads the table). `BETWEEN` (all four forms) was added on the way: it was missing. Verified by 95 + 61 statements against Postgres 16 (outer-join placement of predicates, NULL keys, `IN` lists with NULLs and duplicates, index maintenance across UPDATE/DELETE/DROP INDEX/ALTER TYPE).

| Operation (100,000 rows) | Lethe before 2b | Lethe after 2b | H2 |
|---|---|---|---|
| `count(*) where grp = 7`, index on `grp`, 1,000 matches | 9.8 ms (scan) | **0.65 ms** | 0.15 ms |
| `where grp in (3, 7, 11)` | | 1.4 ms | 0.27 ms |
| join through the index, `where a.id = 5` (1,000 partners) | 164 s class (nested loop) | **0.9 ms** | 0.15 ms |
| self join on pk, 2,000 rows | 77 ms | **24 ms** (the range filter on `a` still scans) | 3.5 ms |
| create the index | | 23 ms | 117 ms |

## 3. First concurrency stress (mixed read/update on a 10,000-row keyed table, 1,500 operations per connection, pgjdbc, loopback)

| Connections | Lethe (ops/s) | errors | H2 (ops/s) | errors |
|---|---|---|---|---|
| 1 | 25,529 | 0 | 141,398 | 0 |
| 4 | 78,027 | 0 | 163,742 | 0 |
| 16 | 98,528 | 0 | 233,654 | 0 |

Before the key probe the single-connection figure was 2,781 ops/s (each operation scanned the table). Lethe scales with connections (3.9x from 1 to 16) and never errored; H2 here runs in-process, Lethe through the pgwire loopback.

## 4. Bake-off session 2 (a different day from session 1; session 3 still needed on another day)

| Measure | Lethe 12-04 | Lethe 12-05 | H2 12-05 |
|---|---|---|---|
| Cold start + first query | 127 ms | 115 ms | 58 ms (2.0x) |
| Empty database + first query (median) | 2.90 ms | 3.05 ms | 0.58 ms |
| Apply the three public schemas (61 statements) | 5.40 ms | 6.21 ms | 4.53 ms |
| Migrated clone + first query (template) | 1.39 ms | 1.57 ms | no templates |
| Reset: rollback after 100 inserts | 0.03 ms | 0.03 ms | 0.20 ms |
| Reset: truncate after 100 inserts | 0.32 ms | 0.43 ms | 0.04 ms |
| Heap, 50 databases (increment over 0) | +9 MB | +9 MB (15 to 24) | harness error at 50 (shared schema names) |

Criterion 2 (within 3x of H2 on cold start, reset and per-database memory) holds again for cold start (2.0x), rollback reset (faster) and memory; the truncate reset is about 11x H2 relatively and 0.4 ms absolutely. Sessions agree within noise. The G1 item (d) stays "one more session on another day pending" (sessions 2 of 3 done).

## 5. What the maintainer decides now

1. (Decided: the fetch of public migration scripts for M2.4b is approved; the sweep follows this report.)
2. (Decided: plain-index scans and join pushdown were built, section 2b.)
3. Continue to M2.5 (SQL breadth I) after the sweep.

Known gaps found on the way (all in the M2.5 corpus): `text || integer` (an `anynonarray` concatenation) is rejected with 42804.
