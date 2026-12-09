# Real-client scenarios (oracle: testcontainers-default)

| Scenario | oracle | h2-pg-mode | zonky-default |
|---|---|---|---|
| hibernate/schema-create-then-validate | ok | ok | ok |
| hibernate/crud-identity-and-sequence-ids | ok | ok | ok |
| hibernate/jpql-joins-paging-aggregates | ok | ok | ok |
| hibernate/unique-violation-is-sqlstate-23 | ok | ok | ok |
| hibernate/optimistic-lock-conflict | ok | ok | ok |
| hibernate/pessimistic-write-skip-locked | ok | ok | ok |
| hibernate/json-column | ok | ok | ok |
| hibernate/array-column | ok | ok | ok |
| hibernate/instant-and-offsetdatetime | ok | ok | ok |
| flyway/migrate-spring-and-quartz-schemas | ok | ok | ok |
| flyway/migrate-timestamptz-alias | ok | FAIL | ok |
| flyway/migrate-partial-unique-index | ok | FAIL | ok |
| flyway/migrate-do-block | ok | FAIL | ok |
| liquibase/update-formatted-sql | ok | ok | ok |
| liquibase/update-xml-typical-types | ok | ok | ok |

- **h2-pg-mode** `flyway/migrate-timestamptz-alias`: JdbcSQLNonTransientException: Unknown data type: "TIMESTAMPTZ"; SQL statement:
- **h2-pg-mode** `flyway/migrate-partial-unique-index`: JdbcSQLSyntaxErrorException: Syntax error in SQL statement "create unique index ux_acct_email_active on acct (lower[*](email)) where deleted_at is null"; expec
- **h2-pg-mode** `flyway/migrate-do-block`: JdbcSQLSyntaxErrorException: Syntax error in SQL statement "[*]do $$ begin if not exists (select 1 from information_schema.tables where table_name = 'audit') t
