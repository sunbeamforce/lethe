# 0002. Initial decisions at roadmap approval

- Status: accepted
- Date: 2026-12-04
- Decides: D1, language, parser strategy, audience, repo, name, D8 (partly)

## Decision
- Language and runtime: Kotlin on the JVM, Maven, JUnit 5, Java 21 or newer.
- Access: pgwire server on a loopback socket first, so tests use the real pgjdbc unchanged; an in-process JDBC driver is optional later (D1).
- Parser: reuse a Postgres grammar or libpg_query bindings rather than a hand-written parser; the concrete choice is made by the M0 parser spike (D2).
- Audience: Spring Boot users first, other frameworks after (via pgwire). In-memory only.
- Repo: standalone, local git, no remote until approved. Name: Lethe (check for collisions in M0; fallbacks Mneme, Mnemosyne).
- Ownership (D8, partly): the maintainer owns the project personally. Still to confirm before anything is public: the git author identity (prefer a noreply address) and that the maintainer's employment terms allow a personal public project.

## Consequences
The build placeholder groupId `dev.lethe` is not a claim on any Maven Central namespace and is replaced when D5/D8 are settled.
