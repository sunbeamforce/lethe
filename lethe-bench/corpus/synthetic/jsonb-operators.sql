select '{"a":{"b":[1,2,3]},"c":"x"}'::jsonb -> 'a' -> 'b' ->> 1;
select '{"a":1,"b":2}'::jsonb @> '{"a":1}'::jsonb;
select '{"a":1}'::jsonb || '{"b":2}'::jsonb;
select jsonb_set('{"a":1}'::jsonb, '{a}', '5'::jsonb);
select jsonb_typeof('[1,2]'::jsonb), jsonb_array_length('[1,2,3]'::jsonb);
create table j (id int, doc jsonb);
insert into j values (1, '{"tags":["x","y"],"n":3}'), (2, '{"tags":["z"],"n":7}');
select id from j where doc ->> 'n' = '7';
select id from j where doc -> 'tags' ? 'x';
