-- probe: ddl / create aggregate
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create function sfn(int,int) returns int language sql as 'select $1+$2';
create aggregate mysum(int) (sfunc = sfn, stype = int, initcond = '0');
select mysum(x) from (values (1),(2),(3)) v(x);
