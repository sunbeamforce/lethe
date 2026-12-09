create table q (id int primary key, st text);
insert into q values (1,'new'),(2,'new'),(3,'done');
begin;
select id from q where st = 'new' order by id limit 1 for update skip locked;
update q set st = 'taken' where id = 1;
commit;
select id, st from q order by id;
select id from q where st = 'new' for update nowait;
