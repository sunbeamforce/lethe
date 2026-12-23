-- sqlstate: exact
-- A boolean column on its own as the condition: the rows come from the statistics and the test costs no operator (plan M7b).
drop table if exists zbo;
create table zbo (id int primary key, flag boolean, note text);
insert into zbo select g, case when g % 4 = 0 then true when g % 4 = 1 then false else null end, 'n' || g from generate_series(1, 4000) g;
analyze zbo;
explain select * from zbo where flag;
explain (costs off) select * from zbo where flag;
explain select count(*) from zbo where flag;
explain select id from zbo where flag;
