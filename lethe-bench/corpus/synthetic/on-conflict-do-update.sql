create table kv (k text primary key, v int, n int default 0);
insert into kv (k, v) values ('a', 1);
insert into kv (k, v) values ('a', 5) on conflict (k) do update set v = excluded.v + kv.v, n = kv.n + 1;
insert into kv (k, v) values ('a', 9) on conflict (k) do update set v = 100 where kv.v > 50;
insert into kv (k, v) values ('b', 2) on conflict do nothing;
insert into kv (k, v) values ('b', 3) on conflict do nothing;
select k, v, n from kv order by k;
