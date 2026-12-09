select 1.0 / 3;
select 5 / 2, -5 / 2, 5 % 3, -5 % 3;
select 0.1 + 0.2;
select 0.1::float8 + 0.2::float8;
select 2147483647 + 1;
select 9223372036854775807::bigint + 1;
select round(2.5), round(3.5), round(2.5::float8), round(-2.5);
select cast(1.005 as numeric(10,2)), 10::numeric / 4;
select 1 / 0;
