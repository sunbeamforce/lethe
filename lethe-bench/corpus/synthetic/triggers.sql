create table item (id serial primary key, name text not null, qty int not null default 0, updated_at timestamp, note text);
create table item_log (id serial primary key, op text, tbl text, lvl text, tg_when text, detail text);
create function touch() returns trigger language plpgsql as $$
begin
  new.updated_at := '2026-01-01 00:00:00';
  return new;
end $$;
create trigger item_touch before insert or update on item for each row execute function touch();
insert into item (name, qty) values ('a', 1), ('b', 2);
select id, name, qty, updated_at from item order by id;
update item set qty = qty + 10 where id = 1;
select id, qty, updated_at from item order by id;
create function logit() returns trigger language plpgsql as $$
begin
  insert into item_log (op, tbl, lvl, tg_when, detail)
  values (tg_op, tg_table_name, tg_level, tg_when, coalesce(new.name, old.name) || ':' || tg_name || ':' || tg_nargs);
  if tg_op = 'DELETE' then return old; end if;
  return new;
end $$;
create trigger item_after after insert or update or delete on item for each row execute function logit('x', 'y');
insert into item (name) values ('c');
update item set qty = 5 where name = 'c';
delete from item where name = 'c';
select op, tbl, lvl, tg_when, detail from item_log order by id;
create function stmt_log() returns trigger language plpgsql as $$
begin
  insert into item_log (op, tbl, lvl, tg_when) values (tg_op, tg_table_name, tg_level, tg_when);
  return null;
end $$;
create trigger item_stmt_b before insert on item for each statement execute function stmt_log();
create trigger item_stmt_a after insert on item for each statement execute function stmt_log();
delete from item_log;
insert into item (name) values ('d'), ('e'), ('f');
select op, lvl, tg_when from item_log where lvl = 'STATEMENT' order by id;
insert into item (name) select 'g' where false;
select count(*) from item_log where lvl = 'STATEMENT';
create function skip_x() returns trigger language plpgsql as $$
begin
  if new.name = 'skip' then return null; end if;
  return new;
end $$;
create trigger item_skip before insert on item for each row execute function skip_x();
insert into item (name) values ('skip'), ('keep');
select name from item where name in ('skip', 'keep') order by name;
create function no_neg() returns trigger language plpgsql as $$
begin
  if new.qty < 0 then raise exception 'negative qty %', new.qty using errcode = '23514'; end if;
  return new;
end $$;
create trigger item_neg before update of qty on item for each row execute function no_neg();
update item set qty = -1 where name = 'keep';
update item set name = 'keep2' where name = 'keep';
select name, qty from item where name like 'keep%';
create function only_big() returns trigger language plpgsql as $$
begin
  insert into item_log (op, tbl, lvl, tg_when, detail) values (tg_op, tg_table_name, tg_level, tg_when, new.qty::text);
  return new;
end $$;
delete from item_log;
create trigger item_big after update on item for each row when (new.qty > old.qty + 100) execute function only_big();
update item set qty = qty + 1 where name = 'keep2';
update item set qty = qty + 1000 where name = 'keep2';
select op, detail from item_log order by id;
create function bad_ret() returns trigger language plpgsql as $$ begin end $$;
create trigger item_bad before insert on item for each row execute function bad_ret();
insert into item (name) values ('zzz');
drop trigger item_bad on item;
insert into item (name) values ('zzz');
create trigger item_touch before insert on item for each row execute function touch();
create or replace trigger item_touch before insert on item for each row execute function touch();
drop function touch();
drop trigger item_touch on item;
drop trigger item_touch on item;
drop trigger if exists item_touch on item;
alter table item disable trigger item_skip;
insert into item (name) values ('skip');
select count(*) from item where name = 'skip';
alter table item enable trigger item_skip;
insert into item (name) values ('skip');
select count(*) from item where name = 'skip';
create function mod_other() returns trigger language plpgsql as $$
begin
  update item set note = 'seen by ' || tg_name where id = new.id;
  return null;
end $$;
create trigger item_other after insert on item for each row execute function mod_other();
insert into item (name) values ('other');
select name, note from item where name = 'other';
create trigger nofunc before insert on item for each row execute function nosuch();
create function not_trig() returns int language sql as $$ select 1 $$;
create trigger wrongfn before insert on item for each row execute function not_trig();
create trigger on_missing before insert on nosuch for each row execute function stmt_log();
create trigger badcol before update of nocol on item for each row execute function stmt_log();
