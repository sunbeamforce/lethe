# 0005. What counts as a "divergence" for Gate G0 criterion 3

- Status: accepted
- Date: 2026-12-04
- Refines: ADR 0003, criterion 3 (does not change any threshold)
- Written before any controlled measurement; prompted by the first informal corpus look (docs/compat/corpus-first-look.md).

## Context
ADR 0003 says H2 "fails or silently differs on at least 15% of corpus items" but does not define "differs". A first informal look compared the column types H2 and real Postgres 16 produce for three public Spring schema scripts: 15 of 133 columns have different type *names* (`timestamp` vs `timestamp without time zone`, `bytea` vs `binary varying`, `text` vs `character varying`), yet nearly all are aliases of the same type. Counting names would inflate the divergence and make criterion 3 meaningless.

## Decision
An item **diverges** on a candidate only when at least one of these holds against the real Postgres 16 oracle:
1. **Failure:** the oracle accepts the statement or script and the candidate rejects it (or the reverse).
2. **Result difference:** the same statement returns a different result set (values, row count, column count), different update count or different generated keys, after the normalisation rules of the harness (row order without `ORDER BY`, float formatting, timestamp precision).
3. **Error difference:** both reject, but with a different SQLSTATE class (the first two characters), or one raises where the other silently succeeds.
4. **Behavioural schema difference:** a schema object accepts or rejects data differently (value ranges, nullability, defaults, unique and check enforcement including partial indexes, collation or case behaviour of text comparison, length limits, time-zone handling).

**Not a divergence:** a different name for the same type (an alias list is kept in `docs/compat/type-aliases.md`: `timestamp` = `timestamp without time zone`, `bytea` = `binary varying`, `text` = unbounded `character varying`, until a behavioural test in category 4 shows otherwise), differences in `version()` text, internal object names, or ordering of unspecified results.

The 15% threshold is counted **per corpus group**: public schema scripts, synthetic feature scripts (one item per feature), and captured client traffic (one item per statement). The criterion passes if **any** group reaches 15%, and the report must show all groups, because a group made of trivial schema scripts will say nothing about application behaviour.

## Consequences
- The synthetic feature scripts (partial unique indexes, `ON CONFLICT`, `jsonb`, `FOR UPDATE SKIP LOCKED`, `DISTINCT ON`, window functions, arrays, `DO` blocks, time-zone handling and so on) are the main evidence for this criterion, and must be written to find real differences, not to flatter or to avoid H2.
- Early signal, recorded honestly: on the three public Spring schema scripts, H2 shows **no behavioural divergence** in the first look (all scripts apply on both). If the other groups also show none, criterion 3 fails and so does the case for the project.
