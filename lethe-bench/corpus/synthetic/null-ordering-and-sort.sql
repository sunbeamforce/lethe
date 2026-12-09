create table n (x int, s text);
insert into n values (3,'b'),(null,'a'),(1,'B'),(2,null),(null,'c');
select x from n order by x;
select x from n order by x desc;
select x from n order by x nulls first;
select s from n order by s;
select s from n order by s desc nulls last;
