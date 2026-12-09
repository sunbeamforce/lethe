create table tc (s text);
insert into tc values ('apple'), ('Banana'), ('cherry'), ('apple2'), ('Apple');
select s from tc order by s;
select 'a' < 'B', 'a' = 'A', 'abc' < 'abd';
select s from tc where s = 'apple';
create unique index ux_tc on tc (s);
insert into tc values ('apple');
