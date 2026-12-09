# 0011. Licence, name and trademark care (D5)

- Status: **accepted** by the maintainer on 2026-12-04 as recommended
- Date: 2026-12-04
- Decides: D5

## Decision (recommended)
- **Apache-2.0** for Lethe (patent grant, compatible with the dependencies in ADR 0004 and with BSD-3-Clause libpg_query and the PostgreSQL License; contributors sign off with DCO).
- Third-party notices file listing libpg_query (BSD-3-Clause), the PostgreSQL License material it contains, and any bundled corpus source with its licence.
- README and docs state "Not affiliated with or endorsed by the PostgreSQL project"; the name must not imply endorsement. The word "Postgres" appears only descriptively ("Postgres-compatible").
- Before any public step: check the name Lethe on GitHub, Maven Central (namespace) and other database projects; fallbacks Mneme, Mnemosyne.
- pglite4j: its pom states no licence, but its repository's LICENSE file is the Apache License 2.0 (checked 2026-12-04), which is compatible with this ADR. Reuse of any of its code still needs a per-file check and notices; using it only as a benchmark target needs nothing.

## Consequences
Accepted. The `LICENSE` file and `NOTICE` are added when the maintainer approves making the repo public (not before); until then the repo stays private with no remote (ADR 0002). Still open from D8: the git author identity for public commits (a GitHub noreply address is preferred) and the maintainer's confirmation that their employment terms allow a personal public project.
