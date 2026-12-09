create table a1 (id int primary key, v int);
create table b1 (id int, add int);
insert into a1 values (1,10),(2,20),(3,30);
insert into b1 values (1,5),(3,7);
update a1 set v = a1.v + b1.add from b1 where a1.id = b1.id;
select id, v from a1 order by id;
delete from a1 using b1 where a1.id = b1.id and b1.add > 6;
select id, v from a1 order by id;
