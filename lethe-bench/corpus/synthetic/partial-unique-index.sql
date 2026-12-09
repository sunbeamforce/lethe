create table t (a int, active boolean);
create unique index ux_t_a_active on t (a) where active;
insert into t values (1, true);
insert into t values (1, false);
insert into t values (1, false);
insert into t values (1, true);
insert into t values (2, true);
select a, active from t order by a, active;
