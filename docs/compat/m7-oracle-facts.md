# M7 stage 0: what PostgreSQL 16.16 does (probes 450 and 451, 2026-12-07)

Everything here was read off the oracle with `pg_locks` inside open transactions; the probe scripts are in the session scratchpad. More facts (SSI anomalies, MERGE, inheritance, EXPLAIN) are added as each stage probes them.

## Table lock modes (relation locks held until the end of the transaction)

| Statement | Mode on the table (and where else) |
|---|---|
| `SELECT` (also through a cursor, a view, a subquery, a join) | `AccessShareLock` on every table read **and on all its indexes** (also for a sequential scan: the planner opens them); a view is locked too |
| `SELECT ... FOR UPDATE / NO KEY UPDATE / SHARE / KEY SHARE` | `RowShareLock` on the table and its indexes |
| `INSERT` (also `ON CONFLICT`) | `RowExclusiveLock` on the table only (no index rows in `pg_locks`) |
| `UPDATE`, `DELETE` | `RowExclusiveLock` on the table and its indexes; a view is locked `RowExclusive` too and so is the base table |
| partitioned table: read, insert, update | parent and every partition get the same mode |
| `TRUNCATE` | `AccessExclusiveLock` (table and its indexes) |
| `CREATE INDEX` | `ShareLock` on the table, `AccessExclusiveLock` on the new index |
| `ADD CONSTRAINT UNIQUE` | `AccessExclusive` and `Share` on the table |
| `ALTER TABLE ADD COLUMN` (with or without a constant default), `SET NOT NULL`, `SET DEFAULT`, `DROP NOT NULL`, `ADD CONSTRAINT CHECK` (also `NOT VALID`), `DROP CONSTRAINT`, `RENAME`, `RENAME COLUMN`, `SET SCHEMA`, `OWNER TO`, `ENABLE ROW LEVEL SECURITY`, `SET TABLESPACE`, `SET LOGGED` | `AccessExclusiveLock` |
| `ALTER TABLE ADD COLUMN` with a volatile default (rewrite) | `AccessExclusive` on table and indexes (+ `Share`) |
| `ALTER TABLE ADD FOREIGN KEY` (also `NOT VALID`) | `ShareRowExclusiveLock` on **both** tables (the referenced table also `RowShare` and `AccessShare` for the check) |
| `ALTER TABLE ... SET (fillfactor | autovacuum_*)`, `CLUSTER ON`, `COMMENT ON TABLE`, `ANALYZE`, `INHERIT` (parent) | `ShareUpdateExclusiveLock` (`INHERIT`: `AccessExclusive` on the child) |
| `CREATE TRIGGER`, `ALTER TABLE ... DISABLE / ENABLE TRIGGER` | `ShareRowExclusiveLock` |
| `REINDEX TABLE` | `ShareLock` on the table, `AccessExclusive` on its indexes |
| `CLUSTER`, `VACUUM FULL` | `AccessExclusiveLock` (table and indexes) |
| `REFRESH MATERIALIZED VIEW` | `AccessExclusive` on the view (`Exclusive` and `Share` while it is built), `AccessShare` on what it reads |
| `DROP INDEX` | `AccessExclusiveLock` on the **table** the index belongs to |
| `DROP TABLE` | `AccessExclusiveLock` (dependent objects need `CASCADE` first) |
| `CREATE VIEW` | `AccessShare` on what it reads, `AccessExclusive` on the view |
| `CREATE TABLE ... (LIKE t)` | `AccessShare` on `t` |
| `GRANT`, `REVOKE` | no relation lock |
| `nextval`, `ALTER SEQUENCE ... RESTART` | `RowExclusiveLock` on the sequence (`ShareRowExclusive` for the alter) |
| `LOCK TABLE ... IN <mode> MODE` | exactly that mode (`ONLY` is accepted) |
| `LOCK TABLE` outside a transaction block | 25P01 |

`pg_locks` also lists the indexes (named like the index) with the modes above; Lethe will list the same rows. Temporary tables lock too (within the session).

## Serializable predicate locks (`SIReadLock` rows in `pg_locks`)

Settings on this server: `max_pred_locks_per_page = 2`, `max_pred_locks_per_relation = -2` (meaning half of `max_pred_locks_per_transaction`), `max_pred_locks_per_transaction = 64`.

The lock set depends on the **plan** (the same query locks differently with `enable_seqscan = off`):

* On a table of one page (`sr_t`, 5 rows, analysed) every plain `select` that the planner runs as a **sequential scan takes one relation lock**: `select * from sr_t where id = 1`, with `limit 1`, `count(*)`, `for update`, even `where v = 3` and `where id > 3`. An `update` on it also takes the relation lock (its own scan).
* With an **index scan** (`set enable_seqscan = off`): `where id = 1` takes the index leaf page (the pkey index page 1; page 0 is the metapage) and one **tuple** lock on the heap (`tuple sr_t 0 1`); `id in (1, 2)` takes the same index page and two tuple locks; **`id in (1, 2, 3)` takes the heap page lock (`page sr_t 0`) instead of three tuple locks**: the third tuple on a page promotes it. A range `id > 2` takes the heap page and the index page.
* On a 13-page table (`sr_big`, 400 rows of 200 bytes) the planner uses an **index scan for `id = 7`** (tuple lock + index page) and a **bitmap scan for `id between 5 and 12`** (heap page 0 and the index page); an index scan forced over most of the table (`id < 380`) takes a heap page lock for each page it touches.
* `ORDER BY id LIMIT 1` through the index: the index page and **one** tuple (early termination). A `select v` through a covering index still takes the tuple lock (the visibility check goes to the heap).
* Writes (`update`, `insert`) add no SIREAD locks of their own.
* `relpages` and `reltuples` after `ANALYZE`: 1 page and 5 rows for the small table, 13 pages and 400 rows for the 400-row table of 200-byte rows (so about 31 rows per page).

## Settings the harness must fix for plans and layout

The embedded oracle ran with autovacuum on; for stages 3b to 6 it runs with `autovacuum = off` (the harness setting is in `ZonkyCandidate`).
