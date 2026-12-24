-- statistics parity for the tables the join corpora use, and a table of every column type (plan M7c, stage H0)
drop table if exists ja, jb, jc, jd, ty, ty_small, ty_big cascade;
create table ja (id int primary key, g int, v int, pad text);
insert into ja select g, g % 50, g, repeat('x', 40) from generate_series(1, 2000) g;
create index ja_g on ja (g);
create table jb (id int primary key, ref int, w int);
insert into jb select g, g % 300 + 1, g from generate_series(1, 500) g;
create index jb_ref on jb (ref);
create table jc (id int primary key, tag int);
insert into jc select g, g % 5 from generate_series(1, 30) g;
create table jd (a int, b int);
insert into jd select g % 100, g from generate_series(1, 800) g;
create table ty (
  i2 smallint, i4 int, i8 bigint, nu numeric(10,2), f4 real, f8 double precision, tx text, vc varchar(20), bp char(6),
  d date, ts timestamp, tz timestamptz, b boolean, u uuid, ba bytea, ip inet, iv interval, sk int, nl int);
insert into ty select (g % 300)::smallint, g % 1000, (g::bigint * 7919) % 100003, ((g * 37) % 5000) / 10.0, ((g * 13) % 700) / 3.0, ((g * 29) % 9000) / 7.0,
  'v' || (g % 450), 'w' || (g % 90), 'c' || (g % 12), date '2020-01-01' + (g % 700), timestamp '2020-01-01 00:00' + (g || ' minutes')::interval,
  timestamptz '2020-01-01 00:00+00' + (g || ' seconds')::interval, g % 3 = 0, md5((g % 800)::text)::uuid, decode(md5((g % 60)::text), 'hex'),
  ('10.' || (g % 200) || '.' || (g % 7) || '.1')::inet, (g % 40 || ' hours')::interval,
  case when g % 3 = 0 then 1 when g % 3 = 1 then 2 else g % 500 end, case when g % 5 = 0 then null else g % 50 end
from generate_series(1, 20000) g;
create table ty_small (k int, grp text, f float8);
insert into ty_small select (g * g) % 120, case when g % 7 = 0 then null else 'x' || (g % 5) end, (g % 50) * 1.5 from generate_series(1, 3000) g;
create table ty_big (k int, v int);
insert into ty_big select g % 977, (g * 31) % 4001 from generate_series(1, 60000) g;
analyze ja; analyze jb; analyze jc; analyze jd; analyze ty; analyze ty_small; analyze ty_big;
