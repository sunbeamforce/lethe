# Synthetic features: h2-pg-mode vs oracle (25 of 33 cases diverge)

Statements by ADR 0005 rule: rule 1: 65 statements in 21 cases, rule 2: 17 statements in 14 cases, rule 3: 2 statements in 2 cases

## advisory-locks: DIVERGES (4 of 4 statements)
- stmt 1 `select pg_try_advisory_lock(42)` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 1 rows) [[true]]
  - target: error 90022: Function "PG_TRY_ADVISORY_LOCK" not found; SQL statement:
- stmt 2 `select pg_try_advisory_lock(42)` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 1 rows) [[true]]
  - target: error 90022: Function "PG_TRY_ADVISORY_LOCK" not found; SQL statement:
- stmt 3 `select pg_advisory_unlock(42)` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 1 rows) [[true]]
  - target: error 90022: Function "PG_ADVISORY_UNLOCK" not found; SQL statement:
- stmt 4 `select pg_advisory_xact_lock(7)` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 1 rows) [[]]
  - target: error 90022: Function "PG_ADVISORY_XACT_LOCK" not found; SQL statement:
## alter-table-forms: same
## arrays: DIVERGES (5 of 9 statements)
- stmt 4 `select unnest(array['a','b'])` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 2 rows) [[a], [b]]
  - target: error 90022: Function "UNNEST" not found; SQL statement:
- stmt 5 `create table a (id int, tags text[])` [1: oracle accepts, target rejects]
  - oracle: count 0
  - target: error 42001: Syntax error in SQL statement "create table a (id int, tags text[*][])"; expected "(, ARRAY, INVISIBLE, VISIBLE, NOT NULL, DEFAULT, GENERATE
- stmt 6 `insert into a values (1, array['x','y']), (2, array['z'])` [1: oracle accepts, target rejects]
  - oracle: count 2
  - target: error 42S04: Table "A" not found (this database is empty); SQL statement:
- stmt 7 `select id from a where 'y' = any(tags)` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 1 rows) [[1]]
  - target: error 42S04: Table "A" not found (this database is empty); SQL statement:
- stmt 8 `select array_agg(id order by id) from a` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 1 rows) [[{1,2}]]
  - target: error 42S04: Table "A" not found (this database is empty); SQL statement:
## boolean-and-casts: same
## case-and-text-compare: same
## check-and-not-null: same
## copy-and-sequences: DIVERGES (2 of 6 statements)
- stmt 3 `select setval('sq', 100)` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 1 rows) [[100]]
  - target: error 90022: Function "SETVAL" not found; SQL statement:
- stmt 4 `select nextval('sq')` [2: result differs]
  - oracle: rows(1 cols, 1 rows) [[103]]
  - target: rows(1 cols, 1 rows) [[11]]
## distinct-on: same
## do-block-plpgsql: DIVERGES (4 of 5 statements)
- stmt 2 `do $$` [1: oracle accepts, target rejects]
  - oracle: count 0
  - target: error 42001: Syntax error in SQL statement "[*]do $$\000abegin\000a  if not exists (select 1 from information_schema.tables where table_name = 'missing_t
- stmt 3 `select id, note from d order by id` [2: result differs]
  - oracle: rows(2 cols, 4 rows) [[1, created], [2, loop], [3, loop], [4, loop]]
  - target: rows(2 cols, 0 rows) []
- stmt 4 `create function twice(x int) returns int language sql as 'select x * 2'` [1: oracle accepts, target rejects]
  - oracle: count 0
  - target: error 42001: Syntax error in SQL statement "create [*]function twice(x int) returns int language sql as 'select x * 2'"; expected "OR REPLACE, FORCE, VIE
- stmt 5 `select twice(21)` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 1 rows) [[42]]
  - target: error 90022: Function "TWICE" not found; SQL statement:
## fk-deferrable-cascade: DIVERGES (6 of 12 statements)
- stmt 2 `create table ch (id int primary key, pid int references p(id) on delete cascade deferrable initially` [1: oracle accepts, target rejects]
  - oracle: count 0
  - target: error 42001: Syntax error in SQL statement "create table ch (id int primary key, pid int references p(id) on delete cascade deferrable [*]initially defer
- stmt 4 `insert into ch values (10, 1), (11, 2)` [1: oracle accepts, target rejects]
  - oracle: count 2
  - target: error 42S02: Table "CH" not found; SQL statement:
- stmt 6 `select id from ch order by id` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 1 rows) [[11]]
  - target: error 42S02: Table "CH" not found; SQL statement:
- stmt 8 `insert into ch values (12, 99)` [1: oracle accepts, target rejects]
  - oracle: count 1
  - target: error 42S02: Table "CH" not found; SQL statement:
- stmt 11 `select id from ch order by id` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 2 rows) [[11], [12]]
  - target: error 42S02: Table "CH" not found; SQL statement:
- stmt 12 `insert into ch values (13, 500)` [3: error class differs]
  - oracle: error 23503: ERROR: insert or update on table "ch" violates foreign key constraint "ch_pid_fkey"
  - target: error 42S02: Table "CH" not found; SQL statement:
## for-update-skip-locked: same
## generate-series: DIVERGES (3 of 3 statements)
- stmt 1 `select generate_series(1, 5)` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 5 rows) [[1], [2], [3], [4]]
  - target: error 90022: Function "GENERATE_SERIES" not found; SQL statement:
- stmt 2 `select generate_series(1, 10, 3)` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 4 rows) [[1], [10], [4], [7]]
  - target: error 90022: Function "GENERATE_SERIES" not found; SQL statement:
- stmt 3 `select * from generate_series('2026-01-01'::date, '2026-01-04'::date, interval '1 day') order by 1` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 4 rows) [[2026-01-01 00:00:00.0], [2026-01-02 00:00:00.0], [2026-01-03 00:00:00.0], [2026-01-04 00:00:00.0]]
  - target: error 22007: Cannot parse "INTERVAL" constant "1 day"; SQL statement:
## generated-columns: DIVERGES (4 of 5 statements)
- stmt 1 `create table g (a int, b int generated always as (a * 2) stored)` [1: oracle accepts, target rejects]
  - oracle: count 0
  - target: error 42001: Syntax error in SQL statement "create table g (a int, b int generated always as (a * 2) [*]stored)"; expected "[, ., ::, AT, FORMAT, *, /, %
- stmt 2 `insert into g (a) values (1), (5)` [1: oracle accepts, target rejects]
  - oracle: count 2
  - target: error 42S04: Table "G" not found (this database is empty); SQL statement:
- stmt 4 `update g set a = 10 where a = 1` [1: oracle accepts, target rejects]
  - oracle: count 1
  - target: error 42S04: Table "G" not found (this database is empty); SQL statement:
- stmt 5 `select a, b from g order by a` [1: oracle accepts, target rejects]
  - oracle: rows(2 cols, 2 rows) [[5, 10], [10, 20]]
  - target: error 42S04: Table "G" not found (this database is empty); SQL statement:
## identity-and-serial: DIVERGES (2 of 12 statements)
- stmt 6 `insert into s2 (id, v) values (99, 'x')` [3: error class differs]
  - oracle: error 428C9: ERROR: cannot insert a non-DEFAULT value into column "id"
  - target: error 90154: Generated column "PUBLIC.S2.ID" cannot be assigned; SQL statement:
- stmt 12 `select currval(pg_get_serial_sequence('s1', 'id'))` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 1 rows) [[2]]
  - target: error 90022: Function "PG_GET_SERIAL_SEQUENCE" not found; SQL statement:
## ilike-and-regex: DIVERGES (2 of 7 statements)
- stmt 4 `select 'foo bar' similar to 'foo %'` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 1 rows) [[true]]
  - target: error 42000: Syntax error in SQL statement "select 'foo bar' similar [*]to 'foo %'"; SQL statement:
- stmt 6 `select substring('abc123' from '[0-9]+')` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 1 rows) [[123]]
  - target: error 22018: Data conversion error converting "[0-9]+"; SQL statement:
## interval-arithmetic: DIVERGES (5 of 5 statements)
- stmt 1 `select '2026-01-31'::date + interval '1 month'` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 1 rows) [[2026-02-28 00:00:00.0]]
  - target: error 22007: Cannot parse "INTERVAL" constant "1 month"; SQL statement:
- stmt 2 `select '2026-03-31'::date - interval '1 month'` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 1 rows) [[2026-02-28 00:00:00.0]]
  - target: error 22007: Cannot parse "INTERVAL" constant "1 month"; SQL statement:
- stmt 3 `select age('2026-03-01'::date, '2025-01-15'::date)` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 1 rows) [[1 years 1 mons 17 days]]
  - target: error 90022: Function "AGE" not found; SQL statement:
- stmt 4 `select '1 day 2 hours'::interval * 2` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 1 rows) [[2 days 4 hours]]
  - target: error 42001: Syntax error in SQL statement "select '1 day 2 hours'::interval [*]* 2"; expected "YEAR, MONTH, DAY, HOUR, MINUTE, SECOND"; SQL statement:
- stmt 5 `select date '2026-03-01' - date '2026-01-01'` [2: result differs]
  - oracle: rows(1 cols, 1 rows) [[59]]
  - target: rows(1 cols, 1 rows) [[INTERVAL '59' DAY]]
## jsonb-operators: DIVERGES (7 of 9 statements)
- stmt 1 `select '{"a":{"b":[1,2,3]},"c":"x"}'::jsonb -> 'a' -> 'b' ->> 1` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 1 rows) [[2]]
  - target: error 42000: Syntax error in SQL statement "select '{""a"":{""b"":[1,2,3]},""c"":""x""}'::jsonb -[*]> 'a' -> 'b' ->> 1"; SQL statement:
- stmt 2 `select '{"a":1,"b":2}'::jsonb @> '{"a":1}'::jsonb` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 1 rows) [[true]]
  - target: error 42000: Syntax error in SQL statement "select '{""a"":1,""b"":2}'::jsonb [*]@> '{""a"":1}'::jsonb"; SQL statement:
- stmt 3 `select '{"a":1}'::jsonb || '{"b":2}'::jsonb` [2: result differs]
  - oracle: rows(1 cols, 1 rows) [[{"a": 1, "b": 2}]]
  - target: rows(1 cols, 1 rows) [["{\"a\":1}""{\"b\":2}"]]
- stmt 4 `select jsonb_set('{"a":1}'::jsonb, '{a}', '5'::jsonb)` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 1 rows) [[{"a": 5}]]
  - target: error 90022: Function "JSONB_SET" not found; SQL statement:
- stmt 5 `select jsonb_typeof('[1,2]'::jsonb), jsonb_array_length('[1,2,3]'::jsonb)` [1: oracle accepts, target rejects]
  - oracle: rows(2 cols, 1 rows) [[array, 3]]
  - target: error 90022: Function "JSONB_TYPEOF" not found; SQL statement:
- stmt 8 `select id from j where doc ->> 'n' = '7'` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 1 rows) [[2]]
  - target: error 42000: Syntax error in SQL statement "select id from j where doc -[*]>> 'n' = '7'"; SQL statement:
- stmt 9 `select id from j where doc -> 'tags' ? 'x'` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 1 rows) [[1]]
  - target: error 42000: Syntax error in SQL statement "select id from j where doc -[*]> 'tags' ? 'x'"; SQL statement:
## lateral-join: DIVERGES (1 of 5 statements)
- stmt 5 `select c.name, l.amt from c left join lateral (select amt from o where o.cid = c.id order by amt des` [1: oracle accepts, target rejects]
  - oracle: rows(2 cols, 2 rows) [[x, 9], [y, 7]]
  - target: error 90022: Function "LATERAL" not found; SQL statement:
## like-escape-and-wildcards: same
## mixed-case-identifiers: DIVERGES (1 of 7 statements)
- stmt 7 `select table_name from information_schema.tables where table_name ilike 'plain'` [2: result differs]
  - oracle: rows(1 cols, 1 rows) [[plain]]
  - target: rows(1 cols, 1 rows) [[PLAIN]]
## null-ordering-and-sort: DIVERGES (3 of 7 statements)
- stmt 3 `select x from n order by x` [2: result differs]
  - oracle: rows(1 cols, 5 rows) [[1], [2], [3], [<null>]]
  - target: rows(1 cols, 5 rows) [[<null>], [<null>], [1], [2]]
- stmt 4 `select x from n order by x desc` [2: result differs]
  - oracle: rows(1 cols, 5 rows) [[<null>], [<null>], [3], [2]]
  - target: rows(1 cols, 5 rows) [[3], [2], [1], [<null>]]
- stmt 6 `select s from n order by s` [2: result differs]
  - oracle: rows(1 cols, 5 rows) [[B], [a], [b], [c]]
  - target: rows(1 cols, 5 rows) [[<null>], [B], [a], [b]]
## numeric-and-integers: DIVERGES (2 of 9 statements)
- stmt 1 `select 1.0 / 3` [2: result differs]
  - oracle: rows(1 cols, 1 rows) [[0.33333333333333333333]]
  - target: rows(1 cols, 1 rows) [[0.333333333333333333333]]
- stmt 7 `select round(2.5), round(3.5), round(2.5::float8), round(-2.5)` [2: result differs]
  - oracle: rows(4 cols, 1 rows) [[3, 4, 2.00000000, -3]]
  - target: rows(4 cols, 1 rows) [[3, 4, 3.00000000, -3]]
## on-conflict-do-update: DIVERGES (3 of 7 statements)
- stmt 3 `insert into kv (k, v) values ('a', 5) on conflict (k) do update set v = excluded.v + kv.v, n = kv.n ` [1: oracle accepts, target rejects]
  - oracle: count 1
  - target: error 42000: Syntax error in SQL statement "insert into kv (k, v) values ('a', 5) [*]on conflict (k) do update set v = excluded.v + kv.v, n = kv.n + 1"; 
- stmt 4 `insert into kv (k, v) values ('a', 9) on conflict (k) do update set v = 100 where kv.v > 50` [1: oracle accepts, target rejects]
  - oracle: count 0
  - target: error 42000: Syntax error in SQL statement "insert into kv (k, v) values ('a', 9) [*]on conflict (k) do update set v = 100 where kv.v > 50"; SQL statemen
- stmt 7 `select k, v, n from kv order by k` [2: result differs]
  - oracle: rows(3 cols, 2 rows) [[a, 6, 1], [b, 2, 0]]
  - target: rows(3 cols, 2 rows) [[a, 1, 0], [b, 2, 0]]
## partial-unique-index: DIVERGES (3 of 8 statements)
- stmt 2 `create unique index ux_t_a_active on t (a) where active` [1: oracle accepts, target rejects]
  - oracle: count 0
  - target: error 42000: Syntax error in SQL statement "create unique index ux_t_a_active on t (a) [*]where active"; SQL statement:
- stmt 6 `insert into t values (1, true)` [1: oracle rejects, target accepts]
  - oracle: error 23505: ERROR: duplicate key value violates unique constraint "ux_t_a_active"
  - target: count 1
- stmt 8 `select a, active from t order by a, active` [2: result differs]
  - oracle: rows(2 cols, 4 rows) [[1, false], [1, false], [1, true], [2, true]]
  - target: rows(2 cols, 5 rows) [[1, false], [1, false], [1, true], [1, true]]
## recursive-cte: DIVERGES (1 of 4 statements)
- stmt 4 `with recursive d as (select id, 0 lvl from tree where parent is null union all select t.id, d.lvl + ` [1: oracle accepts, target rejects]
  - oracle: rows(2 cols, 4 rows) [[1, 0], [2, 1], [3, 1], [4, 2]]
  - target: error 42001: Syntax error in SQL statement "with recursive d [*]as (select id, 0 lvl from tree where parent is null union all select t.id, d.lvl + 1 from
## returning: DIVERGES (4 of 5 statements)
- stmt 2 `insert into r (name) values ('x'), ('y') returning id, name` [1: oracle accepts, target rejects]
  - oracle: rows(2 cols, 2 rows) [[1, x], [2, y]]
  - target: error 42000: Syntax error in SQL statement "insert into r (name) values ('x'), ('y') [*]returning id, name"; SQL statement:
- stmt 3 `update r set name = upper(name) where id = 1 returning id, name` [1: oracle accepts, target rejects]
  - oracle: rows(2 cols, 1 rows) [[1, X]]
  - target: error 42000: Syntax error in SQL statement "update r set name = upper(name) where id = 1 [*]returning id, name"; SQL statement:
- stmt 4 `delete from r where id = 2 returning name` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 1 rows) [[y]]
  - target: error 42000: Syntax error in SQL statement "delete from r where id = 2 [*]returning name"; SQL statement:
- stmt 5 `select id, name from r order by id` [2: result differs]
  - oracle: rows(2 cols, 1 rows) [[1, X]]
  - target: rows(2 cols, 0 rows) []
## string-functions: DIVERGES (5 of 8 statements)
- stmt 2 `select split_part('a,b,c', ',', 2)` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 1 rows) [[b]]
  - target: error 90022: Function "SPLIT_PART" not found; SQL statement:
- stmt 4 `select format('%s-%s', 'x', 7)` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 1 rows) [[x-7]]
  - target: error 90022: Function "FORMAT" not found; SQL statement:
- stmt 5 `select lpad('7', 3, '0'), initcap('hello world'), reverse('abc')` [1: oracle accepts, target rejects]
  - oracle: rows(3 cols, 1 rows) [[007, Hello World, cba]]
  - target: error 90022: Function "INITCAP" not found; SQL statement:
- stmt 7 `select position('c' in 'abc'), overlay('abcdef' placing 'XX' from 2 for 2)` [1: oracle accepts, target rejects]
  - oracle: rows(2 cols, 1 rows) [[3, aXXdef]]
  - target: error 90022: Function "OVERLAY" not found; SQL statement:
- stmt 8 `select md5('abc')` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 1 rows) [[900150983cd24fb0d6963f7d28e17f72]]
  - target: error 90022: Function "MD5" not found; SQL statement:
## timestamptz-and-zone: DIVERGES (9 of 11 statements)
- stmt 2 `select '2026-03-01 12:00:00+06'::timestamptz` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 1 rows) [[2026-03-01 12:00:00.0]]
  - target: error HY004: Unknown data type: "TIMESTAMPTZ"; SQL statement:
- stmt 3 `select ('2026-03-01 12:00:00+06'::timestamptz at time zone 'Asia/Dhaka')` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 1 rows) [[2026-03-01 12:00:00.0]]
  - target: error HY004: Unknown data type: "TIMESTAMPTZ"; SQL statement:
- stmt 4 `select date_trunc('day', '2026-03-01 23:30:00+00'::timestamptz)` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 1 rows) [[2026-03-01 06:00:00.0]]
  - target: error HY004: Unknown data type: "TIMESTAMPTZ"; SQL statement:
- stmt 5 `select extract(epoch from '2026-03-01 00:00:00+00'::timestamptz)` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 1 rows) [[1772323200]]
  - target: error HY004: Unknown data type: "TIMESTAMPTZ"; SQL statement:
- stmt 7 `select '2026-03-01 12:00:00+00'::timestamptz` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 1 rows) [[2026-03-01 18:00:00.0]]
  - target: error HY004: Unknown data type: "TIMESTAMPTZ"; SQL statement:
- stmt 8 `select date_trunc('month', '2026-03-31 20:00:00+00'::timestamptz)` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 1 rows) [[2026-04-01 00:00:00.0]]
  - target: error HY004: Unknown data type: "TIMESTAMPTZ"; SQL statement:
- stmt 9 `create table ts (t timestamptz)` [1: oracle accepts, target rejects]
  - oracle: count 0
  - target: error HY004: Unknown data type: "TIMESTAMPTZ"; SQL statement:
- stmt 10 `insert into ts values ('2026-03-01 00:00:00+00')` [1: oracle accepts, target rejects]
  - oracle: count 1
  - target: error 42S04: Table "TS" not found (this database is empty); SQL statement:
- stmt 11 `select t from ts` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 1 rows) [[2026-03-01 06:00:00.0]]
  - target: error 42S04: Table "TS" not found (this database is empty); SQL statement:
## transaction-time-and-isolation: DIVERGES (3 of 8 statements)
- stmt 3 `select transaction_timestamp() = statement_timestamp()` [1: oracle accepts, target rejects]
  - oracle: rows(1 cols, 1 rows) [[false]]
  - target: error 90022: Function "TRANSACTION_TIMESTAMP" not found; SQL statement:
- stmt 6 `begin isolation level serializable` [1: oracle accepts, target rejects]
  - oracle: count 0
  - target: error 42000: Syntax error in SQL statement "begin [*]isolation level serializable"; SQL statement:
- stmt 7 `show transaction isolation level` [2: result differs]
  - oracle: rows(1 cols, 1 rows) [[serializable]]
  - target: rows(1 cols, 1 rows) [[read committed]]
## truncate-restart-identity: DIVERGES (2 of 5 statements)
- stmt 3 `truncate tr restart identity` [1: oracle accepts, target rejects]
  - oracle: count 0
  - target: error 42001: Syntax error in SQL statement "truncate [*]tr restart identity"; expected "TABLE"; SQL statement:
- stmt 5 `select id, v from tr` [2: result differs]
  - oracle: rows(2 cols, 1 rows) [[1, 9]]
  - target: rows(2 cols, 3 rows) [[1, 1], [2, 2], [3, 9]]
## update-from-delete-using: DIVERGES (2 of 8 statements)
- stmt 7 `delete from a1 using b1 where a1.id = b1.id and b1.add > 6` [1: oracle accepts, target rejects]
  - oracle: count 1
  - target: error 42000: Syntax error in SQL statement "delete from a1 [*]using b1 where a1.id = b1.id and b1.add > 6"; SQL statement:
- stmt 8 `select id, v from a1 order by id` [2: result differs]
  - oracle: rows(2 cols, 2 rows) [[1, 15], [2, 20]]
  - target: rows(2 cols, 3 rows) [[1, 15], [2, 20], [3, 37]]
## varchar-length: same
## window-functions: DIVERGES (1 of 5 statements)
- stmt 5 `select g, avg(v) over (partition by g) from w order by g, v` [2: result differs]
  - oracle: rows(2 cols, 5 rows) [[a, 2], [a, 2], [a, 2], [b, 15]]
  - target: rows(2 cols, 5 rows) [[a, 2.00000000], [a, 2.00000000], [a, 2.00000000], [b, 15.0000000]]
