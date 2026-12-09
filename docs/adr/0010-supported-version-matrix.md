# 0010. Supported Java, Spring Boot and Hibernate versions (D9)

- Status: **accepted** by the maintainer on 2026-12-04 as recommended
- Date: 2026-12-04
- Decides: D9

## Context
Tested so far: Hibernate 7.3.13, Flyway 13.13, Liquibase 5.0.4, pgjdbc 42.7.15, JDK 21 (main build) and JDK 22 (parser spike). ADR 0006 needs a native binding that works below JDK 22 unless the minimum Java version is raised.

## Decision (recommended)
- **Minimum Java 17** for the published artifacts (Spring Boot 3.x baseline), with JNI or JNA for the native parser; use the JDK 22+ native-call API only behind an optional multi-release layer.
- **Spring Boot:** latest 3.x and 4.x; **Hibernate:** latest 6.x and 7.x; CI runs the Spring Boot suites against the newest of each from M6 (roadmap risk "Spring and Hibernate move fast").
- Drop a version line one release after upstream end of support.

## Consequences
A Java 17 compile target for the library modules while the benchmark modules stay on 21; the starter module is tested on 17, 21 and 25.
