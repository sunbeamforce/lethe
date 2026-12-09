# 0009. Real Postgres for the harness in CI and locally (D7)

- Status: **accepted** by the maintainer on 2026-12-04 as recommended
- Date: 2026-12-04
- Decides: D7

## Context
Both Testcontainers (Docker) and zonky (bundled binaries) work in this repo. Measured: zonky starts in about 0.8 s and needs no Docker; the Docker route costs 1.5-2.3 s per JVM and needs a daemon, but is the exact image the oracle is defined by (`postgres:16-alpine`).

## Decision (recommended)
- **CI (Linux):** a GitHub Actions `services: postgres:16` container; the harness connects to it by URL (no Docker-in-Docker, fastest, same server everywhere).
- **Local development:** zonky 16.16 by default (no Docker needed), Testcontainers `postgres:16-alpine` when Docker is available and exact image parity matters.
- Both must report `select version()` with every result, and the harness must assert the major version is 16.

## Consequences
The collation caveat of ADR 0008 applies, and it is about the C library, not the locale name: the Alpine image orders by byte, zonky on macOS orders linguistically, and the Debian-based `postgres:16` service container used in CI orders like glibc `en_US.UTF-8`. Ordering-sensitive cases are tagged and compared only against an oracle whose libc is declared; the CI service container should be the Debian-based image so it matches typical production.
