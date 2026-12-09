create table tr (id serial primary key, v int);
insert into tr (v) values (1), (2);
truncate tr restart identity;
insert into tr (v) values (9);
select id, v from tr;
