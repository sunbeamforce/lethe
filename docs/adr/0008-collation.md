# 0008. Collation (D4)

- Status: **accepted** by the maintainer on 2026-12-04 as recommended
- Date: 2026-12-04
- Decides: D4

## Context
Evidence: text sort order is a silent-difference area even between two real Postgres 16 builds. The synthetic suite found 2 of 33 cases diverging between the Docker Postgres 16 and zonky Postgres 16 (`case-and-text-compare`, `null-ordering-and-sort`). **Cause, verified 2026-12-04:** both report `datcollate = en_US.utf8`, but the Docker image (`postgres:16-alpine`) uses musl libc, which ignores the locale for collation and sorts by byte order (`B, a, b, c`), while zonky on macOS applies real `en_US` ordering (`a, B, b, c`). A Debian/Ubuntu or macOS production database with glibc `en_US.UTF-8` orders like zonky-on-macOS. So the oracle we use for ordering (Alpine) is byte-ordered and is NOT what most production databases do. H2 also sorts NULLs first by default where Postgres sorts them last.

## Decision (recommended)
- Default collation is **`C` (byte order of UTF-8)**: deterministic, identical on every platform and JVM, and equal to what the Alpine oracle actually does. Document it in the compatibility matrix as a known difference from glibc/macOS `en_US.UTF-8` databases.
- Later (not before M5): opt-in `en_US`-like ordering through a documented property, implemented with the JDK's collation facilities or ICU4J, verified by differential tests against an `en_US.UTF-8` oracle.
- NULL ordering follows Postgres (NULLs last ascending, first descending) from M1.

## Consequences
Differential tests must declare the **libc** of the oracle as well as its locale name (`en_US.utf8` on Alpine does not order linguistically); ordering-sensitive cases are compared against a byte-ordered oracle (Alpine) for the `C` default and against a glibc `en_US.UTF-8` oracle (the Debian-based `postgres:16` image) for the opt-in ordering. The harness normaliser must not hide ordering differences caused by collation.
