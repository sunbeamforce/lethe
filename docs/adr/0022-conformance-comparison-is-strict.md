# 0022. Conformance tests compare strictly

- Status: accepted by the maintainer on 2026-12-13 (as part of the 0.2.0 plan, Phase 0)
- Date: 2026-12-13
- Refines: ADR 0005 (does not change it: ADR 0005 stays the rule for the H2 bake-off and Gate G0)

## Context
The differential harness compared errors by SQLSTATE class (the first two characters) unless a corpus asked for `-- sqlstate: exact` (28 of 127 synthetic corpora did), compared decimals by value (not scale) and doubles to 9 digits. That is the right comparison for judging H2 against PostgreSQL (ADR 0005), but an application sees more: the whole SQLSTATE (a unique violation `23505` and a foreign key violation `23503` share a class), the scale of a decimal, and nearly all digits of a double. Forcing strict comparison on the synthetic corpora on 2026-12-13 found 19 differing statements in 10 of the 127 corpora, among them two behaviour bugs (a domain default was copied into the column when the table was created instead of being looked up, and a row's domain constraints were evaluated with supplied columns first instead of in column order).

## Decision
1. The harness has two modes (`Strictness`): **lenient** (ADR 0005 as written, the default, used for targets that are not PostgreSQL) and **strict** (the whole SQLSTATE, decimals with their scale, doubles to 15 significant digits).
2. The conformance tests of Lethe against a real PostgreSQL use **strict**. A difference found by strict comparison is fixed in the engine, not excused by loosening the comparison; a corpus can still opt out explicitly and visibly.
3. Doubles stop at 15 digits because the last digits of `exp`, `sin` and the other transcendental functions come from the platform's maths library and differ between libraries by one unit in the last place; no implementation can match them across platforms.
4. Message text is never compared (unchanged).

## Consequences
The claim "compared on result sets, column types, update counts and the exact SQLSTATE" is true for the conformance suites from 0.2.0. New corpora and probes are written for strict comparison.
