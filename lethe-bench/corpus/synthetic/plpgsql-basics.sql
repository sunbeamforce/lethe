create table t (id int primary key, v int);
create function add1(a int) returns int language plpgsql as $$ begin return a + 1; end $$;
select add1(41), add1(null), add1(1) + add1(2);
create function sq(a int) returns int language sql as $$ select a * a $$;
select sq(7), sq(add1(2));
create function pick(a int, b int default 10) returns int language sql as 'select $1 + $2';
select pick(1), pick(1, 2);
create function label_of(n int) returns text language plpgsql immutable as $$
declare r text;
begin
  if n < 0 then r := 'neg';
  elsif n = 0 then r := 'zero';
  elsif n < 10 then r := 'small';
  else r := 'big';
  end if;
  return r;
end $$;
select label_of(-5), label_of(0), label_of(7), label_of(100);
create function fact(n int) returns bigint language plpgsql as $$
declare r bigint := 1; i int;
begin
  for i in 1..n loop r := r * i; end loop;
  return r;
end $$;
select fact(0), fact(5), fact(15);
create function sumto(n int) returns int language plpgsql as $$
declare s int := 0; i int := 1;
begin
  while i <= n loop s := s + i; i := i + 1; end loop;
  return s;
end $$;
select sumto(10), sumto(0);
create function firstpos(n int) returns int language plpgsql as $$
declare i int := 0;
begin
  loop
    i := i + 1;
    exit when i * i > n;
  end loop;
  return i;
end $$;
select firstpos(50);
create function rev_loop() returns text language plpgsql as $$
declare s text := '';
begin
  for i in reverse 5..1 loop s := s || i::text; end loop;
  for i in 1..10 by 3 loop s := s || '-' || i::text; end loop;
  return s;
end $$;
select rev_loop();
create function skip_even(n int) returns int language plpgsql as $$
declare s int := 0;
begin
  for i in 1..n loop
    continue when i % 2 = 0;
    s := s + i;
  end loop;
  return s;
end $$;
select skip_even(10);
create function nested_exit() returns int language plpgsql as $$
declare c int := 0;
begin
  <<outer>>
  for i in 1..5 loop
    for j in 1..5 loop
      c := c + 1;
      exit outer when i * j >= 6;
    end loop;
  end loop;
  return c;
end $$;
select nested_exit();
create function case_it(n int) returns text language plpgsql as $$
begin
  case n when 1 then return 'one'; when 2, 3 then return 'few'; else return 'many'; end case;
end $$;
select case_it(1), case_it(3), case_it(9);
create function case_search(n int) returns text language plpgsql as $$
begin
  case when n < 5 then return 'lt5'; when n < 10 then return 'lt10'; end case;
  return 'none';
end $$;
select case_search(1), case_search(7);
select case_search(70);
create function count_rows() returns int language plpgsql as $$
declare c int;
begin
  select count(*) into c from t;
  return c;
end $$;
select count_rows();
insert into t values (1, 10), (2, 20), (3, 30);
select count_rows();
create function get_v(i int) returns int language plpgsql as $$
declare r int;
begin
  select v into r from t where id = i;
  if not found then return -1; end if;
  return r;
end $$;
select get_v(2), get_v(99);
create function get_v_strict(i int) returns int language plpgsql as $$
declare r int;
begin
  select v into strict r from t where id = i;
  return r;
end $$;
select get_v_strict(2);
select get_v_strict(99);
create function get_two() returns int language plpgsql as $$
declare r int;
begin
  select v into strict r from t;
  return r;
end $$;
select get_two();
create function bump(i int) returns int language plpgsql as $$
declare n int;
begin
  update t set v = v + 1 where id = i;
  get diagnostics n = row_count;
  return n;
end $$;
select bump(1), bump(1), bump(99);
select id, v from t order by id;
create function total() returns bigint language plpgsql as $$
declare s bigint := 0; r record;
begin
  for r in select id, v from t order by id loop s := s + r.v * r.id; end loop;
  return s;
end $$;
select total();
create function ins_ret(i int) returns int language plpgsql as $$
declare r int;
begin
  insert into t values (i, i * 100) returning v into r;
  return r;
end $$;
select ins_ret(10);
select id, v from t where id = 10;
create function do_perform() returns int language plpgsql as $$
begin
  perform 1;
  perform count(*) from t;
  return 1;
end $$;
select do_perform();
create function dyn(tab text) returns bigint language plpgsql as $$
declare c bigint;
begin
  execute 'select count(*) from ' || quote_ident(tab) into c;
  return c;
end $$;
select dyn('t');
create function dyn_using(i int) returns int language plpgsql as $$
declare r int;
begin
  execute 'select v from t where id = $1' into r using i;
  return r;
end $$;
select dyn_using(2);
create function arr_sum(a int[]) returns int language plpgsql as $$
declare s int := 0; x int;
begin
  foreach x in array a loop s := s + x; end loop;
  return s;
end $$;
select arr_sum(array[1, 2, 3, 4]);
create function arr_build(n int) returns int[] language plpgsql as $$
declare a int[] := '{}';
begin
  for i in 1..n loop a[i] := i * i; end loop;
  return a;
end $$;
select arr_build(4);
create function voidf() returns void language plpgsql as $$ begin null; end $$;
select voidf();
select pg_typeof(voidf());
create function noret() returns int language plpgsql as $$ begin null; end $$;
select noret();
create or replace function add1(a int) returns int language plpgsql as $$ begin return a + 100; end $$;
select add1(1);
create function add1(a int) returns int language plpgsql as $$ begin return 0; end $$;
create or replace function add1(a int) returns bigint language plpgsql as $$ begin return 0; end $$;
create function overload(a int) returns text language sql as $$ select 'int' $$;
create function overload(a text) returns text language sql as $$ select 'text' $$;
select overload(1), overload('x'), overload(1.5::numeric);
drop function overload(int);
select overload(1);
drop function overload;
drop function overload(text);
drop function if exists nosuch_fn();
drop function nosuch_fn();
create function bad_syntax() returns int language plpgsql as $$ begin return 1 end $$;
create function t_in_expr() returns int language plpgsql as $$ begin return (select max(v) from t); end $$;
select t_in_expr();
select id, add1(id) from t order by id;
select id from t where add1(id) > 102 order by id;
