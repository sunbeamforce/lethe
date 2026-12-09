begin;
select now() = now();
select transaction_timestamp() = statement_timestamp();
commit;
show transaction isolation level;
begin isolation level serializable;
show transaction isolation level;
commit;
