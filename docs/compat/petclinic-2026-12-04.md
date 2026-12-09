# Spring PetClinic's Postgres scripts on H2, 2026-12-04

Source: spring-projects/spring-petclinic, commit `1a87d29` (Spring Boot 4.2.0 parent, Apache-2.0), files `db/postgres/schema.sql` and `db/postgres/data.sql` (62 statements). Run statement by statement on the oracle (Postgres 16.16) and each target by `PetClinicScriptsTest`.

| Target | Statements differing | What |
|---|---|---|
| zonky 16.16 (control) | 0 of 62 | |
| H2 2.5.252 `MODE=PostgreSQL` | **6 of 62 (about 10%)** | `CREATE UNIQUE INDEX ... ON pets (owner_id, LOWER(name))` (expression index: syntax error); 5 x `INSERT ... ON CONFLICT (vet_id, specialty_id) DO NOTHING` (syntax error) |

## Reading
- PetClinic ships **separate script sets for H2, MySQL and Postgres** (`db/h2`, `db/mysql`, `db/postgres`) precisely because the SQL is not portable. Its default H2 profile therefore never executes the Postgres scripts: tests run on different SQL than a Postgres deployment, the divergence this project targets. Running the Postgres scripts on H2 fails as shown.
- 10% is below ADR 0003's 15% line for this item on its own, but the item is a single small real app; the point is what the failures are (a unique expression index and the standard `ON CONFLICT` idiom), the same two feature families found by the synthetic scripts and the Flyway scenarios.
- The app itself was not built or run: the script-level result is the relevant evidence, and the H2 profile would run H2's own scripts anyway.
