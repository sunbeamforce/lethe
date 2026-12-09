create table book (
    id bigserial primary key,
    title text not null,
    isbn varchar(20) unique,
    price numeric(10, 2) not null default 0,
    published date,
    created_at timestamp not null default now()
);
create unique index book_title_lower on book (lower(title));
create index book_published on book (published) where published is not null;
insert into book (title, isbn, price, published) values ('Seed Book', 'ISBN-0', 9.99, date '2020-01-01');
