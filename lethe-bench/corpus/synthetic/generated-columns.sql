create table g (a int, b int generated always as (a * 2) stored);
insert into g (a) values (1), (5);
insert into g (a, b) values (2, 3);
update g set a = 10 where a = 1;
select a, b from g order by a;
