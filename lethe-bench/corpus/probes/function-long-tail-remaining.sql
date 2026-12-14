-- probe: function / long tail remaining
-- A selection chosen by the maintainers, not a coverage measure (plan M10, E0.2). Statements run in order on a fresh database; Lethe must agree with PostgreSQL on each.
select to_regproc('now');
select pg_blocking_pids(pg_backend_pid());
select box('(0,0)', '(1,1)');
select multirange('[1,2)'::int4range) is not null;
select ts_lexize('simple', 'A');
select pg_get_functiondef('now'::regproc) is not null;
select jsonb_each('{"a": 1}');
