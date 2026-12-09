create table o (id int, cid int, amt int);
create table c (id int, name text);
insert into c values (1,'x'),(2,'y');
insert into o values (1,1,5),(2,1,9),(3,2,7);
select c.name, l.amt from c left join lateral (select amt from o where o.cid = c.id order by amt desc limit 1) l on true order by c.name;
