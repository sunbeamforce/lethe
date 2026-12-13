-- probe: admin / pg_get_viewdef/ruledef
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
create table pv (a int);
create view pvv as select a from pv;
select pg_get_viewdef('pvv'::regclass);
