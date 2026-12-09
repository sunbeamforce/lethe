create table ev (u int, ts int, kind text);
insert into ev values (1,1,'a'),(1,2,'b'),(2,5,'c'),(2,3,'d'),(3,9,'e');
select distinct on (u) u, ts, kind from ev order by u, ts desc;
