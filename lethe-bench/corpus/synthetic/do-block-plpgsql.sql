create table d (id int, note text);
do $$
begin
  if not exists (select 1 from information_schema.tables where table_name = 'missing_table') then
    insert into d values (1, 'created');
  end if;
  for i in 2..4 loop
    insert into d values (i, 'loop');
  end loop;
end
$$;
select id, note from d order by id;
create function twice(x int) returns int language sql as 'select x * 2';
select twice(21);
