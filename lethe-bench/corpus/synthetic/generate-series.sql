select generate_series(1, 5);
select generate_series(1, 10, 3);
select * from generate_series('2026-01-01'::date, '2026-01-04'::date, interval '1 day') order by 1;
