-- sqlstate: exact
-- UPDATE, DELETE, TRUNCATE over an inheritance tree, ONLY, RETURNING.
drop table if exists c2 cascade;
drop table if exists c1 cascade;
drop table if exists p cascade;
create table p (id int, v text);
create table c1 (extra int) inherits (p);
create table c2 () inherits (c1);
insert into p values (1,'p1'),(2,'p2');
insert into c1 values (3,'c1a',30),(4,'c1b',40);
insert into c2 values (5,'c2a',50);
update p set v = v || '!' where id > 1;
select * from p order by id;
update only p set v = 'only' where id = 1;
select * from p order by id;
delete from p where id = 5;
select * from p order by id;
delete from only p where id = 2;
select * from p order by id;
update p set v = 'x' returning *;
delete from p where id = 4 returning id, v;
select count(*) from c1;
truncate only p;
select * from p order by id;
truncate p;
select count(*) from p;
