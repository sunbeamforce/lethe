# Physical layout model: `ctid`, system columns, page counts (M7 stage 3b, done 2026-12-07)

Lethe keeps no pages, but models the ones PostgreSQL would use (ADR 0016) so that `ctid`, `relpages`, `pg_relation_size` and, in later stages, the predicate locks of SERIALIZABLE follow the server. Switch off with `-Dlethe.layout=off`.

**What matches PostgreSQL 16 (corpus `layout`, 51 statements identical, plus unit tests):**
* `ctid` (type `tid`), `tableoid`, `xmin`, `xmax`, `cmin`, `cmax` as system columns (found by name, not part of `*`); a row's `(page, item)` for tables of fixed-size columns, text, numeric, dates and times, uuid, booleans, nulls (the null bitmap), `char(n)`, `varchar(n)`;
* 8 kB pages with 8,168 usable bytes, 24-byte tuple header, 4-byte line pointers, 8-byte alignment of tuples, short (1-byte) variable-length headers up to 126 bytes, aligned 4-byte ones above;
* inserts append to the last page; a page that cannot take a row is recorded in the free-space map and a later, smaller row can fill it; an update goes to the old version's page when it fits (a same-page update that changes no indexed column leaves a redirect behind after `VACUUM`); deleted, replaced and aborted rows keep their space until an explicit `VACUUM`, which frees it (and line pointers, lowest first); `TRUNCATE` starts over;
* `pg_class.relpages` and `reltuples` as the last `ANALYZE` or `VACUUM` left them (0 and -1 before), `pg_relation_size(table)` from the page count.

**Differences (the model is approximate here):**
* *Page pruning* is not modelled: PostgreSQL frees the space of dead row versions when it reads a page that is nearly full, so on tables whose pages fill up through updates it places new versions in pages Lethe thinks are full.
* Rows with `jsonb`, arrays, ranges, intervals, bytea and geometric types are sized approximately, so their page boundaries can differ; values over 2 kB (TOAST) are sized as 18-byte pointers.
* The order in which a multi-row `UPDATE` visits rows is Lethe's scan order; the server follows its plan (an index scan visits in key order), so the item numbers of several updated rows can be permuted until stage 4.
* Index sizes (`pg_relation_size` of an index, `pg_total_relation_size`, `pg_indexes_size`) are still the old estimates; `VACUUM FULL`, `CLUSTER` and rewriting `ALTER TABLE` do not renumber rows; a cloned database starts with fresh pages.
