#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Sunbeamforce Limited
# Consumer smoke test: a Maven project and a Gradle project outside the reactor use the staged artifacts (tools/validate-bundle.py's input) with the JUnit extension;
# a Spring Boot project (docs/guides/migrating.md) runs its tests that need no Docker. The exit code is 1 if any consumer fails.
# LETHE_CONSUMER_M2=<directory>: one shared local Maven repository for all Maven consumers (default: a fresh one each). CI points it at its dependency cache, so the
# third-party dependencies are not downloaded from Maven Central again and again (Central answers shared runner addresses with HTTP 429).
# Usage: [CLASH=1] tools/consumer-smoke.sh <staging-repo-directory-or-https-URL> <version> [jdk-home ...]   (CLASH=1: the consumer also depends on Chicory 1.6.1, which must not matter)     (default JDKs: the current JAVA_HOME). Gradle: GRADLE=/path/to/gradle-or-gradlew.
set -euo pipefail
case "$1" in
  http://*|https://*) REPO_URL="$1" ;;
  *) REPO_URL="file://$(cd "$1" && pwd)" ;;
esac
VER="$2"; shift 2; HERE="$(cd "$(dirname "$0")" && pwd)"
JDKS=("$@"); [ ${#JDKS[@]} -eq 0 ] && JDKS=("${JAVA_HOME:?set JAVA_HOME or pass JDK homes}")
FAILED=0
M2="${LETHE_CONSUMER_M2:-}"
# run <title> <directory> <command...>: runs the command in the directory, prints the lines that matter and remembers a failure (the exit code of the build, not of the filter)
run() {
  local title="$1" dir="$2"; shift 2
  local log rc=0
  log="$(mktemp)"
  echo "== $title"
  ( cd "$dir" && "$@" ) > "$log" 2>&1 || rc=$?
  grep -E "Tests run:|ERROR|BUILD|PASSED|FAILED|WARNING: " "$log" | head -n 14 || true
  if [ "$rc" -ne 0 ]; then echo "CONSUMER FAILED (exit $rc): $title"; FAILED=1; fi
  if ! grep -q -E "Tests run: [1-9]|PASSED" "$log"; then echo "CONSUMER RAN NO TESTS: $title"; FAILED=1; fi
}
FIRST=1
for J in "${JDKS[@]}"; do
  JV="$("$J/bin/java" -version 2>&1 | head -1)"
  W="$(mktemp -d)"; cp -R "$HERE/consumer-smoke/maven/." "$W/"
  if [ -n "${CLASH:-}" ]; then python3 - "$W/pom.xml" <<'PY'
import sys
p=sys.argv[1]; s=open(p).read()
dep="".join("    <dependency><groupId>com.dylibso.chicory</groupId><artifactId>%s</artifactId><version>1.6.1</version><scope>test</scope></dependency>\n" % a for a in ("runtime","wasm","wasi","log"))
open(p,"w").write(s.replace("  <dependencies>\n","  <dependencies>\n"+dep,1))
PY
  fi
  JAVA_HOME="$J" run "Maven consumer on $JV" "$W" mvn -B -Dlethe.repo="$REPO_URL" -Dlethe.version="$VER" -Dmaven.repo.local="${M2:-$W/.m2}" test
  if [ -z "${CLASH:-}" ]; then   # a profile artifact selects its PostgreSQL major (ADR 0025): one consumer run per supported major, on the first JDK
    if [ -n "$FIRST" ]; then
      for P in 16 17 18 19; do
        PW="$(mktemp -d)"; cp -R "$HERE/consumer-smoke/maven/." "$PW/"
        JAVA_HOME="$J" run "Profile artifact lethe-profile-pg$P on $JV" "$PW" mvn -B -Dlethe.repo="$REPO_URL" -Dlethe.version="$VER" -Dlethe.profile="$P" -Dmaven.repo.local="${M2:-$PW/.m2}" test -Dtest=ProfileSmokeTest
      done
    fi
  fi
  if [ -n "${GRADLE:-}" ]; then
    G="$(mktemp -d)"; cp -R "$HERE/consumer-smoke/gradle/." "$G/"
    JAVA_HOME="$J" run "Gradle consumer on $JV" "$G" "$GRADLE" --no-daemon -Plethe.repo="$REPO_URL" -Plethe.version="$VER" ${CLASH:+-Plethe.clash=true} -Dorg.gradle.java.installations.paths="$J" test
  fi
  if [ -n "$FIRST" ] && [ -z "${CLASH:-}" ]; then   # the Spring Boot project once, on the first JDK
    SP="$(mktemp -d)"; cp -R "$HERE/consumer-smoke/spring-migration/." "$SP/"
    JAVA_HOME="$J" run "Spring Boot migration consumer on $JV" "$SP" mvn -B -Dlethe.repo="$REPO_URL" -Dlethe.version="$VER" -Dmaven.repo.local="${M2:-$SP/.m2}" \
      test -Dtest='SqlDifferencesTest,OrderRepositoryTest,LethePlainTest'
  fi
  FIRST=""
done
exit "$FAILED"
