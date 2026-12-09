# 0021. Chicory is embedded and relocated inside lethe-sql

- Status: accepted
- Date: 2026-12-09
- Follows: ADR 0020 (the WebAssembly parser is the default). Evidence: the clash reproduced in `lethe-capture` and in a scratch consumer project (2026-12-09), and the same consumer passing against the relocated build.

## Context
The default parser runs on the Chicory WebAssembly runtime. As an ordinary transitive dependency, its version is chosen by the consumer's build tool among all libraries that use it. A library that needs an older Chicory (`pglite4j` uses 1.6.1) wins Maven's nearest-wins mediation, 1.6.1 lacks a class the generated parser needs, and the first statement fails. The clash was real inside this repository, not hypothetical.

## Decision
`lethe-sql` embeds the four Chicory jars it needs (`runtime`, `wasm`, `wasi`, `log`, 1.7.5) and relocates them with `maven-shade-plugin` to `com.sunbeamforce.lethe.sql.internal.chicory`; the generated parser classes are rewritten to match. The published POM has no Chicory dependency (dependency-reduced POM). Inside the reactor Chicory remains a normal dependency, so the module's own tests and the downstream modules' tests run on real Chicory classes. Every published jar carries `META-INF/LICENSE`, `NOTICE` and `THIRD-PARTY-NOTICES.md` (Chicory's jars have no notice of their own, and Apache-2.0 requires the licence and attribution to travel with embedded code).

## Consequences
* Measured: jar 1.26 MB to 1.71 MB; builds reproducible; a consumer with Chicory 1.6.1 passes; the bundle validator and the consumer smoke projects (Maven and Gradle, with and without Chicory 1.6.1) check all of it.
* Stack traces show the relocated package names.
* The public API exposes no Chicory type, so users cannot see the change. A Chicory upgrade changes only the pinned version and the generated classes.
* The clash error message added for unshaded builds stays for people building inside the repository.

## Alternatives rejected
Plain dependency with documentation (the user has to fix their build); a dedicated class loader for the parser (more code, slower start); a version range (does not help when another library pins an older version).
