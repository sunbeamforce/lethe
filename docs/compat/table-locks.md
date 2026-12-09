# Table locks in Lethe (M7 stage 1, done 2026-12-07)

Lethe models PostgreSQL's table-level locks: the eight modes (`ACCESS SHARE` ... `ACCESS EXCLUSIVE`) with the documented conflict matrix, a first-come queue (a request also waits behind an earlier waiter it conflicts with), `lock_timeout`, `NOWAIT`, deadlock detection through the same wait graph as row locks, release at commit, rollback and `ROLLBACK TO SAVEPOINT`, `pg_locks` rows (`locktype = 'relation'`) and `wait_event = 'relation'` in `pg_stat_activity`. Switch off with `-Dlethe.tableLocks=off`.

What takes which mode (checked statement by statement against PostgreSQL 16.16, see m7-oracle-facts.md): reads `ACCESS SHARE`, `FOR UPDATE/SHARE` `ROW SHARE`, `INSERT/UPDATE/DELETE` `ROW EXCLUSIVE`, `CREATE INDEX` `SHARE`, `CREATE TRIGGER` and foreign keys `SHARE ROW EXCLUSIVE`, `TRUNCATE`, `DROP TABLE` and most `ALTER TABLE` forms `ACCESS EXCLUSIVE`, `ALTER TABLE ... SET (storage option)` `SHARE UPDATE EXCLUSIVE`, `LOCK TABLE` the mode asked for.

Also done: a view locks what it reads, a partitioned table locks its partitions, `pg_locks` lists a table's indexes next to the table for reads, updates, deletes, `TRUNCATE`, `ANALYZE`, `REINDEX` and `CLUSTER` (display only; they never make anybody wait), and `RENAME`, `SET SCHEMA`, `OWNER TO`, `COMMENT ON TABLE`, `ANALYZE`, `VACUUM`, `REFRESH MATERIALIZED VIEW` lock as the server does. Locks are taken while the statement is analysed, as on the server.

Still different (the lock *listing*, not who waits): extra index and system rows for `CREATE INDEX`, `ADD CONSTRAINT UNIQUE`, `ADD FOREIGN KEY` (the referenced table's `ROW SHARE`), `REFRESH MATERIALIZED VIEW`, `CLUSTER` and a rewriting `ADD COLUMN`; no lock yet for sequences (`nextval`, `ALTER SEQUENCE`), `COPY`, `CREATE TABLE ... (LIKE ...)`, `CREATE VIEW` (the new view), `DROP INDEX` (locks its table) and cursors' index rows.

Known difference: an uncommitted `DROP TABLE` (or `ALTER TABLE ... RENAME`) is visible to other sessions at once, so they fail with 42P01 where PostgreSQL makes them wait for the lock.
