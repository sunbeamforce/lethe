-- sqlstate: exact
drop table if exists mt, ms cascade;
create table mt (id int primary key, v int, note text default 'dflt');
create table ms (id int, v int);
insert into mt values (1, 10, 'one'), (2, 20, 'two'), (3, 30, 'three');
insert into ms values (2, 200), (3, 300), (4, 400), (5, 500);
merge into mt t using ms s on t.id = s.id when matched and s.v > 250 then delete when matched then update set v = s.v when not matched then insert (id, v) values (s.id, s.v) returning merge_action(), t.id, t.v, t.note, s.id as sid;
select * from mt order by id;
merge into mt t using (values (1, 11), (9, 90)) s(id, v) on t.id = s.id when matched then update set v = s.v when not matched then insert values (s.id, s.v, 'new') returning merge_action() as act, *;
merge into mt t using ms s on t.id = s.id when matched then do nothing returning merge_action(), t.id;
merge into mt t using ms s on t.id = s.id when matched then update set v = t.v + 1 returning t.id, t.v, merge_action() = 'UPDATE' as upd;
select merge_action();
update mt set v = 1 returning merge_action();
merge into mt t using ms s on t.id = s.id when matched then update set note = 'x' returning (select count(*) from mt), t.note;
with m as (merge into mt t using ms s on t.id = s.id when matched then update set note = 'cte' returning t.id, merge_action() as a) select * from m order by id;
merge into mt t using ms s on t.id = s.id when not matched then insert (id, v) values (s.id + 100, s.v) returning t.id, t.v, s.v as sv;
merge into mt t using ms s on t.id = s.id when matched then delete returning t.id;
select count(*) from mt;
