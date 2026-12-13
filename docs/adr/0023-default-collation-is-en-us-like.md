# 0023. The default text collation follows en_US

- Status: accepted by the maintainer on 2026-12-14 (decision D9 of the 0.2.0 plan)
- Date: 2026-12-14
- Replaces: the default-collation decision of ADR 0008 (the other points of ADR 0008, such as NULL ordering, stand)

## Context
ADR 0008 chose `C` (byte order) as the default so that ordering would be identical on every platform and JVM. The cost is a silent difference that applications see: PostgreSQL databases are usually created with an `en_US` locale (the Debian and Docker images, most hosted services), where text sorts case-insensitively first and ignores accents and most punctuation at the first level. Measured on 2026-12-14 on a real PostgreSQL 16 with glibc `en_US.utf8`, on 360 strings:

| Pairs ordered as PostgreSQL's `en_US.utf8` orders them | `C` | Java collator (`Locale.US`) | PostgreSQL's ICU `en-US-x-icu` |
|---|---|---|---|
| Ordinary text (letters, case, accents, digits; 78 to 104 strings) | 73 to 76% | 100% | 100% |
| Strings with spaces, hyphens, underscores and punctuation (all 360) | 73% | 95% | 94% |

Sorting `b A a B _z Z é e` gives `a A b B e é _z Z` on PostgreSQL and `A B Z _z a b e é` with `C`; `'a' < 'B'` is true on PostgreSQL and false with `C`. Exact equality with glibc is not achievable: PostgreSQL's own glibc and ICU collations disagree on about 6% of pairs of the punctuation-heavy sample, and glibc ordering changes between glibc versions.

## Decision
1. The default collation is an **approximation of `en_US.UTF-8` built on the JDK's `java.text.Collator`** (`Locale.US`, tertiary strength, canonical decomposition), with ties broken by byte order, as PostgreSQL does for deterministic collations. Equality stays bytewise.
2. `-Dlethe.collation=C` selects byte order for the whole database, and `COLLATE "C"` on a column or expression gives it exactly, as today.
3. The approximation is documented as an approximation: it agrees with glibc `en_US` on ordinary text and mostly on punctuation-heavy text, not byte for byte.
4. `datcollate` and `datctype` report `en_US.utf8` (or `C` under the property), and `pg_collation` lists the collations that exist.
5. Conformance tests for collation run against a glibc `en_US.UTF-8` oracle (the Debian `postgres` image or an equivalent), as ADR 0008 already required.

## Consequences
* A behaviour change for users of 0.1: `ORDER BY` on text, `<`, `>`, `BETWEEN`, `MIN`, `MAX` and text indexes follow the new default. It is allowed in 0.x and goes into the changelog; `-Dlethe.collation=C` restores the old behaviour.
* Sorting and comparison cost more than a byte compare; text index and sort paths must use the collator's keys.
* Case mapping (`upper`, `lower`, `initcap`) and `ILIKE` under a locale are part of the same work (plan workstream W10).
* The dashboard states the oracle's platform and locale for every collation-dependent number.
