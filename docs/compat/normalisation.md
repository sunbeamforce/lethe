# Harness normalisation rules (differential harness, `lethe-testkit`)

Applied to both sides before ADR 0005 comparison:
- Result rows without a top-level `ORDER BY` are sorted; with `ORDER BY` the order is compared.
- Column labels are lower-cased; column count is compared, JDBC type names are not (aliases, see ADR 0005).
- Decimals are compared **by numeric value, not scale** (`2.0` = `2.00` = `2`). Added 2026-12-04 after the first H2 run compared `2.00000000` with `2.0000000000000000` as different. A different *value* (for example `0.33333333333333333333` vs `0.333333333333333333333` for `1.0/3`) still diverges.
- Floating point is formatted to 9 significant digits (float8) or 6 (float4).
- Arrays are compared element-wise; byte arrays as hex; NULL as a marker distinct from the string `<null>` only by position.
- Errors are compared by SQLSTATE class (first two characters); message text is never compared.
