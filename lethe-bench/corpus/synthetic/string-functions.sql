select concat_ws(',', 'a', null, 'c');
select split_part('a,b,c', ',', 2);
select left('abcdef', 2), right('abcdef', 2);
select format('%s-%s', 'x', 7);
select lpad('7', 3, '0'), initcap('hello world'), reverse('abc');
select string_agg(x, ',' order by x) from (values ('b'),('a'),('c')) v(x);
select position('c' in 'abc'), overlay('abcdef' placing 'XX' from 2 for 2);
select md5('abc');
