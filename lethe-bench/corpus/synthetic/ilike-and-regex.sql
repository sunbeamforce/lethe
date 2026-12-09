select 'Hello' ilike 'h%';
select 'abc123' ~ '^[a-z]+[0-9]+$';
select 'abc' ~* 'ABC';
select 'foo bar' similar to 'foo %';
select regexp_replace('a1b22', '[0-9]+', '#', 'g');
select substring('abc123' from '[0-9]+');
select 'a_b' like 'a\_b';
