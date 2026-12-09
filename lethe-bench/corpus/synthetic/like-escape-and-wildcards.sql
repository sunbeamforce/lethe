select 'a%b' like 'a\%b', 'axb' like 'a\%b', 'a_b' like 'a_b';
select 'abc' like 'a%', 'ABC' like 'a%';
select 'a.b' like 'a.b', 'axb' like 'a.b';
