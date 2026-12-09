with recursive n(x) as (select 1 union all select x + 1 from n where x < 5) select sum(x) from n;
create table tree (id int, parent int);
insert into tree values (1,null),(2,1),(3,1),(4,2);
with recursive d as (select id, 0 lvl from tree where parent is null union all select t.id, d.lvl + 1 from tree t join d on t.parent = d.id) select id, lvl from d order by id;
