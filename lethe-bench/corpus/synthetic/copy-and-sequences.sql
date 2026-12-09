create sequence sq start 5 increment 3;
select nextval('sq'), nextval('sq'), currval('sq');
select setval('sq', 100);
select nextval('sq');
alter sequence sq restart with 1;
select nextval('sq');
