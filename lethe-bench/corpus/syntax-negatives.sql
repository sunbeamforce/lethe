-- Deliberately invalid statements: real Postgres must reject each with a syntax error (42601).
select from from t;
creat table x (a int);
select * form t;
insert into t values (1, 2;
select (1 + ;
update set a = 1;
create table t (a int,, b int);
select 1 2 3;
delete t where a = 1;
alter table add column x int;
select a, from t;
create index on;
