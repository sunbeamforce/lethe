# Type name aliases (not divergences)

ADR 0005 treats a different spelling of the same type as no divergence. The aliases PostgreSQL documents (https://www.postgresql.org/docs/current/datatype.html) and Lethe normalises the same way when it reports a type name:

| SQL spelling | Canonical name reported in catalogs |
|---|---|
| `int`, `integer`, `int4` | `integer` (`int4` in `pg_type.typname`) |
| `smallint`, `int2` | `smallint` (`int2`) |
| `bigint`, `int8` | `bigint` (`int8`) |
| `real`, `float4` | `real` (`float4`) |
| `double precision`, `float8` | `double precision` (`float8`) |
| `decimal`, `numeric` | `numeric` |
| `bool`, `boolean` | `boolean` |
| `varchar(n)`, `character varying(n)` | `character varying` |
| `char(n)`, `character(n)` | `character` (`bpchar`) |
| `timestamp`, `timestamp without time zone` | `timestamp without time zone` |
| `timestamptz`, `timestamp with time zone` | `timestamp with time zone` |
| `time`, `time without time zone` | `time without time zone` |
| `timetz`, `time with time zone` | `time with time zone` |
| `varbit`, `bit varying` | `bit varying` |
| `serial`, `bigserial`, `smallserial` | `integer`, `bigint`, `smallint` with a sequence default |

Not aliases (the early example in ADR 0005 that lists `bytea` and `text` as aliases is wrong and is superseded by this page): `bytea` has no alias, and `text` is a distinct type from `character varying`.
