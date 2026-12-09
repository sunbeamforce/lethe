# 0018: Ownership and Maven namespace

Status: accepted 2026-12-08 (decision of the project owner).

## Decision

* **Owner and copyright holder:** Sunbeamforce Limited. The licence and file headers will read `Copyright (c) <year> Sunbeamforce Limited`.
* **Repository:** the GitHub account `sunbeamforce` (an account of type user, used for the company; the company has two developers and no paid plan). Anything published from it appears as a personal-account project; the company identity is stated in `LICENSE`, `README`, `SECURITY.md` and the Maven POM (`organization`, `developers`, `scm`, `licenses`). A free GitHub organization with another name can take over later; moving a repository keeps its history and redirects the old URL.
* **Maven group:** `com.sunbeamforce` (artifacts such as `com.sunbeamforce:lethe-engine`), verified on Maven Central by a DNS TXT record on `sunbeamforce.com`.
* **Commit identity before publication:** to be decided with the history audit (today commits carry the placeholder `Lethe Project <noreply@example.invalid>`).

## Not decided yet

* Licence (Apache-2.0 or MIT).
* Whether the Java packages `dev.lethe.*` are renamed to `com.sunbeamforce.lethe.*` before the first release (the Maven group need not match the package names, but the convention says the package prefix is a domain the owner holds).
* The name "Lethe": GitHub, Maven Central and trademark check.
* Free open-source programs (Claude for Open Source, Copilot for maintainers) depend on the project's popularity, not on account type: apply after the project has users.

## Consequences

Nothing is pushed or published by this decision. The M8 publish plan will be written against it and brought for approval.
