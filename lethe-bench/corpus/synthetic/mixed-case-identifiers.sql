create table "MixedCase" (id int, "Val" int);
insert into "MixedCase" values (1, 2);
select "Val" from "MixedCase";
select val from "MixedCase";
create table Plain (Id int);
select id from plain;
select table_name from information_schema.tables where table_name ilike 'plain';
