# PetClinic smoke (Gate G1 item f), 2026-12-04

Spring PetClinic (`spring-projects/spring-petclinic`, shallow clone of main at commit 1a87d29, Spring Boot 4.2.0, Java 21) built with its own Maven wrapper in a temp directory outside this repo, run with its `postgres` profile (schema and data from its own `db/postgres` scripts, `spring.sql.init.mode=always`) through HikariCP and JPA, once against **Lethe** (standalone `com.sunbeamforce.lethe.server.MainKt`) and once against **real Postgres 16.16** (zonky, C locale), both starting from an empty database.

The same 18 HTTP requests (`petclinic-smoke-probe.sh`) were sent to both: home, owner list and search (hit, miss), owner pages, create owner (valid and invalid), edit owner, add pet (valid and invalid), add visit, vets (HTML and JSON), unknown owner.

**Result: 18 of 18 identical** (HTTP status and response body, with CSRF tokens and timestamps normalised). Startup on Lethe succeeded with its own schema and data scripts.

Caveats: 18 requests is a smoke test, not coverage; one run; PetClinic's source and dependencies were downloaded for this run with the user's approval and are not part of the repository.
