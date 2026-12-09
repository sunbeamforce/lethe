create table w (g text, v int);
insert into w values ('a',1),('a',3),('a',2),('b',10),('b',20);
select g, v, row_number() over (partition by g order by v) rn, sum(v) over (partition by g order by v) running from w order by g, v;
select g, v, lag(v) over (partition by g order by v) prev, rank() over (order by v desc) rk from w order by g, v;
select g, avg(v) over (partition by g) from w order by g, v;
