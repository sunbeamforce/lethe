create table v (s varchar(3));
insert into v values ('abc');
insert into v values ('abcd');
select length(s) from v;
create table t2 (s text);
insert into t2 values (repeat('x', 5000));
select length(s) from t2;
