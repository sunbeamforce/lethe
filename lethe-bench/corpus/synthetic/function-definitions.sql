-- sqlstate: exact
drop function if exists f1(int), f2(int, text), f3(), f4(int[]), f5(text), f6(int, int), f7(variadic int[]), f8(out int, out text), f9(int), f10(int), f11(), f12(text, numeric), f13(int);
drop procedure if exists p1(int), p2();
create function f1(a int) returns int language sql immutable as $$ select a + 1 $$;
create function f2(a int, b text default 'x') returns text language plpgsql stable strict as $$ begin return b || a; end $$;
create function f3() returns void language plpgsql as $$ begin null; end $$;
create function f4(a int[]) returns setof int language sql as $$ select unnest(a) $$;
create function f5(t text) returns table (n int, s text) language sql as $$ select 1, t $$;
create function f6(a int, b int default 5) returns int language sql security definer as $$ select a * b $$;
create function f7(variadic xs int[]) returns int language sql as $$ select cardinality(xs) $$;
create function f9(a int) returns int language sql set search_path = public as $$ select a $$;
create function f10(a int) returns int language plpgsql volatile as $$
declare
  x int := a;
begin
  return x * 2;
end
$$;
create function f11() returns trigger language plpgsql as $$ begin return new; end $$;
create function f12(a text, b numeric(10,2) default 1.5) returns numeric language sql as $$ select b $$;
create function f13(a int default null) returns int language sql as $$ select coalesce(a, 0) $$;
create procedure p1(a int) language plpgsql as $$ begin null; end $$;
create procedure p2() language sql as $$ select 1 $$;
select pg_get_functiondef('f1'::regproc);
select pg_get_functiondef('f2'::regproc);
select pg_get_functiondef('f3'::regproc);
select pg_get_functiondef('f4'::regproc);
select pg_get_functiondef('f5'::regproc);
select pg_get_functiondef('f6'::regproc);
select pg_get_functiondef('f7'::regproc);
select pg_get_functiondef('f9'::regproc);
select pg_get_functiondef('f10'::regproc);
select pg_get_functiondef('f11'::regproc);
select pg_get_functiondef('f12'::regproc);
select pg_get_functiondef('f13'::regproc);
select pg_get_functiondef('p1'::regproc);
select pg_get_functiondef('p2'::regproc);
select pg_get_functiondef('f1(int)'::regprocedure);
select pg_get_functiondef(oid) from pg_proc where proname = 'f2';
select 'f2'::regproc::oid = (select oid from pg_proc where proname = 'f2'), pg_get_function_arguments('f2'::regproc);
select pg_get_function_arguments('f2'::regproc), pg_get_function_arguments('f6'::regproc), pg_get_function_arguments('f7'::regproc);
select pg_get_function_identity_arguments('f2'::regproc), pg_get_function_identity_arguments('f6'::regproc);
select pg_get_function_result('f1'::regproc), pg_get_function_result('f4'::regproc), pg_get_function_result('f5'::regproc), pg_get_function_result('f3'::regproc), pg_get_function_result('f11'::regproc);
select pg_get_function_result('p1'::regproc);
select pg_get_functiondef(0), pg_get_functiondef(null);
select pg_get_functiondef(null);
select length(pg_get_functiondef('f10'::regproc));
