create table orders (
    id bigserial primary key,
    customer text not null,
    total numeric(10, 2) not null default 0
);
create index orders_open on orders (customer) where total > 0;
insert into orders (customer, total) values ('seed', 1.00);
