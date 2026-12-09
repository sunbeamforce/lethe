create table r (id serial primary key, name text not null);
insert into r (name) values ('x'), ('y') returning id, name;
update r set name = upper(name) where id = 1 returning id, name;
delete from r where id = 2 returning name;
select id, name from r order by id;
