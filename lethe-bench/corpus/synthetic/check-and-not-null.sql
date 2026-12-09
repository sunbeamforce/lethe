create table cn (a int not null, b int check (b > 0), c text default 'dflt');
insert into cn (a, b) values (1, 1);
insert into cn (a, b) values (null, 1);
insert into cn (a, b) values (1, 0);
insert into cn (a) values (2);
select a, b, c from cn order by a;
