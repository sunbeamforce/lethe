## What changes for a user

## How it was checked
- [ ] differential case added or updated (`lethe-bench/corpus/synthetic` or `.mscript`) and green against real PostgreSQL 16 (and 17 where behaviour differs)
- [ ] unit tests; `mvn -B verify -pl '!lethe-bench,!lethe-capture,!lethe-conformance'`
- [ ] new source files carry the SPDX header (`python3 tools/spdx.py --check`)
- [ ] behaviour taken from the PostgreSQL documentation and the oracle, not from server source
- [ ] I have signed the CLA (`CLA.md`)
