# 0016. A model of the server's physical layout (heap pages and btree leaf pages)

- Status: accepted
- Date: 2026-12-07
- Decides: that the engine keeps, beside its row versions, a model of the heap pages and btree leaf pages PostgreSQL would use (M7 stage 3b)

## Context
Lethe stores row versions in memory with no pages (M1). M7 asks for `SERIALIZABLE` in which the same transactions fail as on PostgreSQL. Probes (docs/compat/m7-oracle-facts.md) show that predicate locks promote from tuple to **page** after two tuple locks on one page, and a read of one row can lock a whole relation, so which transactions conflict depends on which page a row is on. `EXPLAIN` estimates for a table never analysed also come from its page count. `ctid`, `pg_relation_size` and `relpages` need pages too.

## Decision
The engine models, per table and index, the pages the server would use: a heap page holds the tuples that fit in 8 kB after the header and line pointers (tuple size from the column types, alignment and the 24-byte header), rows are appended in insertion order, an updated tuple stays on its page when it fits, space is reclaimed by `VACUUM` and by the server's opportunistic pruning, a btree is one leaf page up to its capacity and splits at the server's fill factor. The model is checked against the oracle through `ctid`, `relpages`, `pg_relation_size` and `pg_locks`. It does not store data in pages; it assigns each row version a (page, item) and tracks free space.

## Consequences
The promise is limited to tables of test size (a few thousand rows, at most one level of btree) and schedules in which autovacuum does not run (the oracle runs with `autovacuum = off`); beyond that outcomes can differ and the compat page says so. Cost: memory for the page map and a little work per insert and update.
