# MERGE in Lethe (M7 stage 2, done 2026-12-07)

`MERGE INTO target [AS a] USING source ON cond WHEN [NOT] MATCHED [AND cond] THEN UPDATE | DELETE | INSERT | DO NOTHING`, as PostgreSQL 16 has it (no `RETURNING`, no `WHEN NOT MATCHED BY SOURCE`: both are syntax errors there too). Sources: a table, a subquery, `VALUES`, a CTE. The tag is `MERGE n` (rows inserted, updated and deleted).

Checked against the real server in the corpora `merge` (60 statements) and `merge-privileges` (51: privileges per action, column privileges, row level security, identity and generated columns) with the whole SQLSTATE, and the script `merge-concurrent` (waiting on a row another transaction changes, then judging the join and the `WHEN` conditions again on the new version, as the server does under READ COMMITTED):

* the same row hit twice by an `UPDATE` or `DELETE` is 21000 `MERGE command cannot affect row a second time` (with the hint); a clause that does nothing never triggers it;
* clauses are tried in order, an unconditional clause followed by another is 42601 `unreachable WHEN clause specified after unconditional WHEN clause`; `WHEN NOT MATCHED` cannot name target columns (42P01);
* views and materialized views are refused (0A000), partitioned targets work (rows move between partitions on a key update), triggers fire (row triggers per action, statement triggers per action kind present);
* row level security: rows the `SELECT` policy hides are not matched; an `UPDATE` or `DELETE` policy that rejects a matched row is an error (`target row violates row-level security policy (USING expression)`), unlike a plain `UPDATE`, which skips the row.

Not done: `OVERRIDING SYSTEM|USER VALUE` in an `INSERT` clause is refused (0A000); the join is a nested loop over the target rows (fine for test data, slow for tens of thousands of rows on both sides); `MERGE` into a table with inheritance children waits for stage 3.
