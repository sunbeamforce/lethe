# 0025. The default PostgreSQL profile is 19, and a version is selected by a dependency

- Status: accepted by the maintainer on 2026-12-14 (follow-up of decision D8 of the 0.2.0 plan)
- Date: 2026-12-14
- Refines: ADR 0024 (which PostgreSQL versions Lethe supports)

## Context
Until now the version was chosen only by the JVM-wide system property `-Dlethe.postgres.version` and defaulted to 16. The property is read globally in eight places of the engine, so in practice the whole JVM shares one version. Teams want to choose the version where they already choose their dependencies, without JVM arguments, in Maven or Gradle alike.

## Decision
1. **The default profile is the newest supported major, 19**, when nothing selects another. This changes what an unconfigured 0.1 user sees; it goes into the changelog and the user guide says how to pin 16.
2. **A version is selected by a dependency.** There is one tiny artifact per supported major, `lethe-profile-pg16`, `lethe-profile-pg17`, `lethe-profile-pg18` and `lethe-profile-pg19`. Each contains only a Java service-provider declaration of its major. Adding one to the test dependencies selects that major for the module; the parsers of all supported majors stay inside `lethe-sql`.
3. **Precedence:** an explicit `-Dlethe.postgres.version` wins, then a profile artifact on the class path, then the default (19). Two different profile artifacts on one class path are an error that names both; nothing falls back silently.
4. **Scope:** the choice is per class path, so every test of a module shares it. Per test class or per Spring context selection (`@LetheTest(postgres = ...)`) is not part of 0.2.0.
5. The profile artifacts are published modules: the bill of materials, the release bundle validation and the Central rehearsal list them, and each is covered by the consumer checks.

## Consequences
* The default changes from 16 to 19; the changelog and the guides say so, and `lethe-profile-pg16` or the property restores 16.
* Four more small artifacts to publish and keep in the bundle checks.
* `lethe-sql` carries four WebAssembly parsers (about 1.1 to 1.5 MB each), so the jar grows by about 3 MB compared with 0.1.0.
