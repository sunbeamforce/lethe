create table acct (id int primary key, bal int not null check (bal >= 0));
create table audit (id serial primary key, msg text);
insert into acct values (1, 100), (2, 50);
create function try_div(a int, b int) returns text language plpgsql as $$
begin
  return (a / b)::text;
exception when division_by_zero then return 'div0';
end $$;
select try_div(10, 2), try_div(1, 0);
create function try_insert(i int) returns text language plpgsql as $$
begin
  insert into acct values (i, 1);
  return 'ok';
exception
  when unique_violation then return 'dup';
  when check_violation then return 'chk';
  when others then return 'other:' || sqlstate;
end $$;
select try_insert(3), try_insert(3), try_insert(1);
select id, bal from acct order by id;
create function transfer(a int, b int, amt int) returns text language plpgsql as $$
begin
  update acct set bal = bal - amt where id = a;
  update acct set bal = bal + amt where id = b;
  insert into audit (msg) values ('moved ' || amt);
  return 'done';
exception when check_violation then
  return 'insufficient';
end $$;
select transfer(2, 1, 20), transfer(2, 1, 100);
select id, bal from acct order by id;
select count(*) from audit;
create function partial() returns int language plpgsql as $$
declare n int;
begin
  insert into audit (msg) values ('before');
  begin
    insert into audit (msg) values ('inner');
    raise exception 'boom';
  exception when raise_exception then
    insert into audit (msg) values ('handler');
  end;
  insert into audit (msg) values ('after');
  select count(*) into n from audit where msg in ('before', 'inner', 'handler', 'after');
  return n;
end $$;
select partial();
select msg from audit where msg in ('before', 'inner', 'handler', 'after') order by id;
create function msgs() returns text language plpgsql as $$
begin
  raise exception 'custom % and %', 1, 'two' using errcode = '22023', hint = 'h', detail = 'd';
exception when others then
  return sqlstate || '|' || sqlerrm;
end $$;
select msgs();
create function reraise() returns text language plpgsql as $$
begin
  begin
    raise exception 'inner problem';
  exception when others then
    raise;
  end;
exception when others then
  return 'outer caught: ' || sqlerrm;
end $$;
select reraise();
create function diag() returns text language plpgsql as $$
declare m text; s text; d text;
begin
  raise exception 'xx' using detail = 'dd', hint = 'hh', errcode = 'P0001';
exception when others then
  get stacked diagnostics m = message_text, s = returned_sqlstate, d = pg_exception_detail;
  return m || ',' || s || ',' || d;
end $$;
select diag();
create function cond_names() returns text language plpgsql as $$
declare r text := '';
begin
  begin perform 1/0; exception when division_by_zero then r := r || 'a'; end;
  begin perform 'x'::int; exception when invalid_text_representation then r := r || 'b'; end;
  begin perform (select 1 from acct where false) / 0; exception when data_exception then r := r || 'c'; end;
  begin insert into acct values (1, 1); exception when integrity_constraint_violation then r := r || 'd'; end;
  begin raise sqlstate '12345' using message = 'custom'; exception when sqlstate '12345' then r := r || 'e'; end;
  begin perform nosuch_function(); exception when undefined_function then r := r || 'f'; end;
  begin perform * from nosuch_table; exception when undefined_table then r := r || 'g'; end;
  return r;
end $$;
select cond_names();
create function uncaught() returns int language plpgsql as $$ begin return 1 / 0; end $$;
select uncaught();
create function raise_levels() returns int language plpgsql as $$
begin
  raise notice 'n %', 1; raise warning 'w'; raise info 'i'; raise log 'l'; raise debug 'd';
  return 1;
end $$;
select raise_levels();
create function bad_raise() returns int language plpgsql as $$ begin raise exception 'too few %'; return 1; end $$;
select bad_raise();
create function bad_raise2() returns int language plpgsql as $$ begin raise exception 'none' , 1; return 1; end $$;
select bad_raise2();
create function assert_it(n int) returns int language plpgsql as $$ begin assert n > 0, 'n must be positive'; return n; end $$;
select assert_it(1);
select assert_it(-1);
create function assert_bare(n int) returns int language plpgsql as $$ begin assert n > 0; return n; end $$;
select assert_bare(0);
create function series(n int) returns setof int language plpgsql as $$
begin
  for i in 1..n loop return next i * i; end loop;
  return;
end $$;
select * from series(4);
select count(*), sum(s) from series(10) s;
select series(3) is null;
create function pairs(n int) returns table(a int, b text) language plpgsql as $$
begin
  for i in 1..n loop a := i; b := 'v' || i; return next; end loop;
end $$;
select * from pairs(3) order by a;
select b from pairs(2) where a = 2;
create function from_query() returns table(id int, bal int) language plpgsql as $$
begin
  return query select acct.id, acct.bal from acct order by acct.id;
end $$;
select * from from_query();
create function sql_set(n int) returns setof int language sql as $$ select g from generate_series(1, n) g $$;
select * from sql_set(3);
create function sql_tab(n int) returns table(x int, y int) language sql as $$ select g, g * 2 from generate_series(1, n) g $$;
select * from sql_tab(2);
select y from sql_tab(3) where x = 3;
create function rows_of_table() returns setof acct language sql as $$ select * from acct $$;
select id from rows_of_table() order by id;
do $$ begin insert into audit (msg) values ('from do'); end $$;
select msg from audit where msg = 'from do';
do $$ declare x int := 2; begin x := x * 21; insert into audit (msg) values ('x=' || x); end $$;
select msg from audit where msg like 'x=%';
do $$ begin perform 1/0; end $$;
do $$ begin raise exception 'from do'; end $$;
do $$ begin raise notice 'hello'; end $$;
do language plpgsql $$ begin null; end $$;
do language nosuchlang $$ begin null; end $$;
do $$ begin this is not valid; end $$;
create procedure add_audit(m text) language plpgsql as $$ begin insert into audit (msg) values (m); end $$;
call add_audit('proc one');
call add_audit('proc two');
select msg from audit where msg like 'proc %' order by id;
call nosuch_proc();
create procedure with_default(a int, b int default 5) language sql as $$ insert into audit (msg) values ('d' || ($1 + $2)) $$;
call with_default(1);
call with_default(1, 2);
select msg from audit where msg like 'd%' order by msg;
create function strict_f(a int, b int) returns int language plpgsql strict as $$ begin return coalesce(a, 0) + coalesce(b, 0); end $$;
select strict_f(1, 2), strict_f(null, 2), strict_f(1, null);
create function fib(n int) returns int language plpgsql as $$
begin
  if n < 2 then return n; end if;
  return fib(n - 1) + fib(n - 2);
end $$;
select fib(15);
create function default_args(a int, b text default 'x', c int default 3) returns text language sql as $$ select a || b || c $$;
select default_args(1), default_args(1, 'y'), default_args(1, 'y', 9);
create function found_check() returns text language plpgsql as $$
declare r text := '';
begin
  perform 1 from acct where id = 1; r := r || (case when found then 'y' else 'n' end);
  perform 1 from acct where id = 99; r := r || (case when found then 'y' else 'n' end);
  update acct set bal = bal where id = 1; r := r || (case when found then 'y' else 'n' end);
  update acct set bal = bal where id = 99; r := r || (case when found then 'y' else 'n' end);
  return r;
end $$;
select found_check();
create function dyn_dml(i int, b int) returns int language plpgsql as $$
declare n int;
begin
  execute format('update acct set bal = %s where id = $1', b) using i;
  get diagnostics n = row_count;
  return n;
end $$;
select dyn_dml(1, 7), dyn_dml(99, 7);
select bal from acct where id = 1;
create function dyn_err() returns int language plpgsql as $$ begin execute 'select 1 from nosuch'; return 1; end $$;
select dyn_err();
create function loop_rec() returns text language plpgsql as $$
declare r record; s text := '';
begin
  for r in select id, bal from acct order by id loop s := s || r.id || ':' || r.bal || ' '; end loop;
  return s;
end $$;
select loop_rec();
create function no_dest() returns int language plpgsql as $$ begin select 1; return 1; end $$;
select no_dest();
create function shadow(a int) returns int language plpgsql as $$
declare a2 int := a * 2;
begin
  <<blk>>
  declare a2 int := 100;
  begin
    return a2 + blk.a2;
  end;
end $$;
select shadow(1);
create function volatile_sees(i int) returns int language plpgsql volatile as $$
declare n int;
begin
  insert into audit (msg) values ('v' || i);
  select count(*) into n from audit where msg = 'v' || i;
  return n;
end $$;
select volatile_sees(1), volatile_sees(1);
create function exc_in_loop() returns int language plpgsql as $$
declare n int := 0;
begin
  for i in 1..5 loop
    begin
      if i % 2 = 0 then raise exception 'even'; end if;
      n := n + 1;
    exception when raise_exception then n := n + 10;
    end;
  end loop;
  return n;
end $$;
select exc_in_loop();
