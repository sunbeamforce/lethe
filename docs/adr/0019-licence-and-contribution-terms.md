# 0019: Licence and contribution terms

Status: accepted 2026-12-08 (decision of the project owner). Nothing is published yet.

## Decision

* **Licence of the open core:** Apache-2.0, copyright holder Sunbeamforce Limited (ADR 0018). The name "Lethe" and any logo are not licensed (Apache-2.0 section 6); a short trademark policy will say what others may do with the name.
* **Business model:** open core. The engine, SQL parser, wire server and the JUnit and Spring integrations stay open. Paid offerings (hosted or shared service, team and CI features, packaged non-JVM launchers, support and long-term-support contracts) live in separate closed modules and repositories, never in this repository or its history.
* **Outside contributions are expected and are accepted under a contributor licence agreement (CLA)**, signed once through a CLA bot on pull requests. The CLA lets Sunbeamforce Limited use, sublicense and relicense contributions (including in commercial products) while the contributor keeps the copyright. No outside code is merged before the CLA is in place; the two company developers sign it too.
* **Dependencies:** permissive licences only for anything shipped (rule since 2026-12-07). JNA is used under its Apache-2.0 option. The release build fails on copyleft in shipped scope.

## Still to do before any publication (M8)

README for outsiders (the current one says "planning"), `LICENSE` and `NOTICE`, finished `THIRD-PARTY-NOTICES.md` shipped inside the jars, `CONTRIBUTING.md` and CLA text (lawyer review), trademark policy and name search, `SECURITY.md`, dependency licence report in CI, history audit and commit identity, Maven Central namespace verification (`com.sunbeamforce`, DNS TXT on sunbeamforce.com), decision on the `dev.lethe.*` package names, first version `0.x` marked experimental.

## Consequences

Anyone may use, modify and redistribute the open core, including commercially; Sunbeamforce Limited keeps the freedom to sell separate products and, through the CLA, to include contributions in them.
