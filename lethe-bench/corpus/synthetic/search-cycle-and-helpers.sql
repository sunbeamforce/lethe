-- WITH RECURSIVE ... SEARCH and CYCLE (PostgreSQL 14 and later)
create table sc_edge (a int, b int);
insert into sc_edge values (1, 2), (2, 3), (3, 1), (3, 4), (4, 5);
with recursive t(x, y) as (select 1, 2 union all select t.y, e.b from t join sc_edge e on e.a = t.y) search depth first by x set ord cycle x set is_c using pth select * from t order by ord;
with recursive t(x, y) as (select 1, 2 union all select t.y, e.b from t join sc_edge e on e.a = t.y) search breadth first by x, y set ord cycle x, y set is_c to 'Y' default 'N' using pth select * from t order by ord;
with recursive t(x, y) as (select 1, 2 union all select t.y, e.b from t join sc_edge e on e.a = t.y) cycle y set is_c using pth select x, y, is_c from t order by pth;
with recursive t(x, y) as (select 1, 2 union all select t.y, e.b from t join sc_edge e on e.a = t.y where e.b > t.y) search depth first by y set ord select x, y, ord from t order by ord;
with recursive t(x, y) as (select 1, 2 union all select t.y, e.b from t join sc_edge e on e.a = t.y where e.b > t.y) search breadth first by y set seq select x, y, seq from t order by seq, x;
with recursive t(x, y) as (select 1, 2 union all select t.y, e.b from t join sc_edge e on e.a = t.y) cycle y set is_c to true default false using pth select count(*), count(*) filter (where is_c) from t;
with recursive t(x, y) as (select 1, 2 union all select t.y, e.b from t join sc_edge e on e.a = t.y) cycle nosuch set is_c using pth select * from t;
with recursive t(x, y) as (select 1, 2 union all select t.y, e.b from t join sc_edge e on e.a = t.y) search depth first by nosuch set ord select * from t;
select a.x, a.n from information_schema._pg_expandarray(array[10, 20, 30]) a;
select (information_schema._pg_expandarray(array['p', 'q'])).n;
select '2000-02-02 +00'::timestamp, '2000-02-02 +05:30'::timestamp, '2000-02-02 -08'::timestamp, '2000-02-02 UTC'::timestamp, '2000-02-02 +05'::date, '2000-02-02 BC'::date;
select '2000-02-02 +00'::timestamptz at time zone 'UTC', '2000-02-02 UTC'::timestamptz at time zone 'UTC';
