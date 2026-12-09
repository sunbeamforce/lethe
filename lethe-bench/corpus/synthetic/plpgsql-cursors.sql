create table t (id int primary key, name text);
insert into t select g, 'n' || g from generate_series(1, 6) g;
create function open_all() returns refcursor language plpgsql as $$
declare rc refcursor;
begin
  open rc for select id, name from t order by id;
  return rc;
end $$;
begin;
select open_all()::text;
fetch next from "<unnamed portal 1>";
fetch 2 from "<unnamed portal 1>";
fetch all from "<unnamed portal 1>";
close "<unnamed portal 1>";
commit;
create function named(cname refcursor, lim int) returns refcursor language plpgsql as $$
begin
  open cname for select id from t order by id limit lim;
  return cname;
end $$;
begin;
select named('mycur', 3)::text;
fetch all from mycur;
fetch backward 1 from mycur;
select named('mycur', 1)::text;
close mycur;
select named('mycur', 2)::text;
fetch next from mycur;
commit;
select named('gone', 2)::text;
fetch next from gone;
create function bound_sum() returns int language plpgsql as $$
declare
  c cursor for select id from t order by id;
  v int; total int := 0;
begin
  open c;
  loop
    fetch c into v;
    exit when not found;
    total := total + v;
  end loop;
  close c;
  return total;
end $$;
select bound_sum();
create function bound_args(lo int, hi int) returns text language plpgsql as $$
declare
  c cursor (a int, b int) for select id, name from t where id between a and b order by id;
  r record; res text := '';
begin
  open c(lo, hi);
  loop
    fetch c into r;
    exit when not found;
    res := res || r.id || ':' || r.name || ' ';
  end loop;
  close c;
  return res;
end $$;
select bound_args(2, 4), bound_args(5, 99), bound_args(50, 60);
create function for_cursor() returns int language plpgsql as $$
declare
  c cursor (lim int) for select id from t where id <= lim order by id;
  r record; n int := 0;
begin
  for r in c(4) loop n := n + r.id; end loop;
  for r in c(2) loop n := n + 100 * r.id; end loop;
  return n;
end $$;
select for_cursor();
create function dir_moves() returns text language plpgsql as $$
declare
  c scroll cursor for select id from t order by id;
  v int; res text := '';
begin
  open c;
  fetch last from c into v; res := res || v;
  fetch prior from c into v; res := res || ',' || v;
  fetch absolute 2 from c into v; res := res || ',' || v;
  fetch relative 2 from c into v; res := res || ',' || v;
  move first from c;
  fetch next from c into v; res := res || ',' || v;
  move forward 2 from c;
  fetch next from c into v; res := res || ',' || v;
  fetch next from c into v; res := res || ',' || v;
  fetch next from c into v; res := res || ',' || coalesce(v::text, 'null') || ',' || found;
  fetch prior from c into v; res := res || ',' || v;
  close c;
  return res;
end $$;
select dir_moves();
create function open_twice() returns int language plpgsql as $$
declare c cursor for select 1;
begin open c; open c; return 1; end $$;
select open_twice();
create function fetch_closed() returns int language plpgsql as $$
declare c cursor for select 1; v int;
begin open c; close c; fetch c into v; return v; end $$;
select fetch_closed();
create function fetch_unopened() returns int language plpgsql as $$
declare c cursor for select 1; v int;
begin fetch c into v; return v; end $$;
select fetch_unopened();
create function null_cursor() returns int language plpgsql as $$
declare c refcursor; v int;
begin fetch c into v; return v; end $$;
select null_cursor();
create function dyn_open(q text) returns refcursor language plpgsql as $$
declare c refcursor := 'dyn';
begin open c for execute q; return c; end $$;
begin;
select dyn_open('select id * 2 as x from t order by id')::text;
fetch 2 from dyn;
close dyn;
select dyn_open('select 1 from nosuch')::text;
rollback;
create function found_after_move() returns text language plpgsql as $$
declare c cursor for select id from t order by id; res text;
begin
  open c;
  move forward 3 from c; res := found::text;
  move forward 10 from c; res := res || ',' || found;
  move forward 1 from c; res := res || ',' || found;
  close c;
  return res;
end $$;
select found_after_move();
create function nested_cursors() returns text language plpgsql as $$
declare
  outer_c cursor for select id from t where id <= 2 order by id;
  inner_c cursor (x int) for select id * 10 from t where id <= x order by id;
  a int; b int; res text := '';
begin
  open outer_c;
  loop
    fetch outer_c into a;
    exit when not found;
    open inner_c(a);
    loop
      fetch inner_c into b;
      exit when not found;
      res := res || a || '/' || b || ' ';
    end loop;
    close inner_c;
  end loop;
  close outer_c;
  return res;
end $$;
select nested_cursors();
select typname, oid from pg_type where typname = 'refcursor';
select 'abc'::refcursor, pg_typeof('abc'::refcursor), 'abc'::refcursor::text;
