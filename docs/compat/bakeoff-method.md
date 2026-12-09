# Bake-off method (M0 WP4), as implemented

Governed by ADR 0003 (criteria, method rules) and ADR 0005 (divergence). This file says how the numbers are produced so anyone can rerun them.

## Reproduce
```
export JAVA_HOME=$(/usr/libexec/java_home -v 21)
mvn -o -B compile org.apache.maven.plugins:maven-dependency-plugin:3.6.1:build-classpath \
    -pl lethe-testkit,lethe-bench -Dmdep.outputFile=target/classpath.txt      # writes lethe-bench/target/classpath.txt
python3 lethe-bench/run-bakeoff.py docs/compat/raw/bakeoff-<label>.txt [candidate ids]   # COLD_RUNS=20 by default
```
Candidate ids: `h2-pg-mode`, `zonky-default`, `zonky-tuned`, `testcontainers-default`, `testcontainers-tuned`, `pglite4j`.

## What is measured
- **Cold start (per candidate, 20 runs, each in a fresh JVM):** wall-clock of the whole JVM process measured outside by the driver, plus the in-JVM time from `start()` to the first answered `select 1`. Includes everything a CI job pays on a fresh JVM (class loading, engine boot, first connection, first query). Does not include Docker image pulls or one-time unpacking of binaries that are already cached (the very first zonky start after install is slower; see smoke notes).
- **Warm operations (one JVM per candidate, 5 warm-ups then 20 recorded, median and p95):** empty database plus first query; applying the public schemas (Spring Batch, Spring Session, Quartz: 3 scripts, 61 statements); migrated clone via `CREATE DATABASE ... TEMPLATE` where the candidate supports it; reset after a test by rollback and by `TRUNCATE` (reset step only, after 100 inserts).
- Every candidate is driven through the same `Candidate` interface (`lethe-bench`); the real-Postgres candidates run Postgres 16.16; tuned variants set `fsync=off`, `synchronous_commit=off`, `full_page_writes=off` (Testcontainers also uses tmpfs for the data directory; zonky cannot on macOS).

## Not yet measured (planned)
Memory per database (1, 10, 50) including external processes, four parallel JVM forks, concurrency (1/4/16 connections, `FOR UPDATE` blocking, deadlock), footprint, and the Postgres 17 oracle for pglite4j.

## Known limits of the numbers
- One laptop (Apple Silicon, 12 cores, 24 GiB), not idle: other sessions run Docker containers and builds, so each session records the load average and running-container count before and after. Report spread across sessions, not the best run (ADR 0003 asks for three sessions on different days).
- Docker Desktop runs Postgres in a Linux VM, so Testcontainers numbers differ from Linux CI.
- pglite4j keeps one JVM-wide instance and becomes unusable after the first SQL error, so only error-free operations are measured for it and it supports no independent databases.
