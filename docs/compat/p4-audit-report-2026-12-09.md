# Audit of the public tree (P4, Gate G3), 2026-12-09

What was checked before the repository history was replaced by a single commit, how, and what was found. The private patterns the identity check uses are deliberately not recorded here.

## Method
* **Export:** `tools/make-public-tree.sh` exports a commit with `git archive` (tracked files only) into an empty directory, leaves out the paths in `tools/public-tree-exclude.txt` (`docs/plans`, the maintainers' status log (not in this repository): the owner's decision), rewrites the references to them (`tools/public-tree-rewrite.py`), and creates one commit by `Sunbeamforce Limited <opensource@sunbeamforce.com>`. The real history (357 commits) is kept as a verified bundle outside both repositories and is never pushed.
* **Audit:** `tools/audit-public-tree.py` on the exported tree: private identity patterns in file names, text and the strings of binaries; local paths and private addresses; keys and tokens; gitleaks (pinned image, 0 leaks); hygiene (debris, large files, executables, required files); third-party corpus files listed in the manifest; Markdown links and document references that must resolve inside the tree; licence statements.
* The scanner was tested by planting a private name, a home-directory path, a token and a private file name in a copy: all four were reported.

## Findings and what was done
| Finding | Resolution |
|---|---|
| Private application names and a home-directory name in 4 and 2 historic commits; one commit under a personal-mail identity | Not carried over: the public repository starts from one new commit. |
| Plans and a status log written while the project was private | Excluded from the public tree (owner's decision); references rewritten. |
| `THIRD-PARTY-NOTICES.md` named Hibernate ORM as LGPL-2.1; the 7.x source used as evidence is Apache-2.0 | Corrected. |
| Recorded client traffic had been captured with Liquibase 5.0.4 (Functional Source License, not permissive) | Re-captured with Liquibase 4.24.0 (Apache-2.0); inventory note added; 17 of 17 client scenarios pass on Lethe with 4.24. |
| Corpus files `migration-*-postgresql.sql` not individually named in the manifest | Manifest lists the files. |
| WebAssembly modules had the executable bit | Removed (and the build script no longer sets it). |
| Dead references (a type alias page cited by ADR 0005 never existed) | `docs/compat/type-aliases.md` written (and the ADR's wrong `bytea` example noted as superseded). |
| Excerpts quoted from other projects' examples | Attributed in `THIRD-PARTY-NOTICES.md`. |
| Time zone `Asia/Dhaka` and the city Dhaka in tests and one smoke script | Left in place (owner's decision): it is a normal PostgreSQL zone. |
| A different Chicory version on a consumer's class path breaks the parser (found by `lethe-capture`, whose bake-off dependency brings 1.6.1) | One Chicory version managed for all modules; a clear error names the conflict; documented in the user guide. |

## Licence statements confirmed against the version used
Flyway (Apache-2.0, repository `LICENSE`), Hibernate ORM 7 (Apache-2.0), Spring Data examples and Spring PetClinic (Apache-2.0), Liquibase 4.24.0 (Apache-2.0, POM), pgjdbc 42.7.15 (BSD-2-Clause), zonky embedded-postgres 2.2.3 (Apache-2.0), Testcontainers 2.0.5 (MIT), pglite4j (Apache-2.0, repository `LICENSE`), H2 2.5.252 (MPL-2.0 or EPL-1.0; benchmark target only), libpg_query (BSD-3-Clause; PostgreSQL licence for the server source it contains), Chicory 1.7.5 (Apache-2.0; embedded and relocated in lethe-sql).

## What was read by a person, not matched by a pattern
The proper names in the documentation (an extracted list of about 400 capitalised words was read: products, public projects, standard time zones and place names; web articles cited in the demand-evidence pages are public); the raw evidence files (`docs/compat/raw`: tool output and public-schema statements); the statement inventory used by the parser tests (public schema scripts and synthetic statements).
