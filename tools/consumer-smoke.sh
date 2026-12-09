#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Sunbeamforce Limited
# Consumer smoke test: a Maven project and a Gradle project outside the reactor use the staged artifacts (tools/validate-bundle.py's input) with the JUnit extension.
# Usage: [CLASH=1] tools/consumer-smoke.sh <staging-repo> <version> [jdk-home ...]   (CLASH=1: the consumer also depends on Chicory 1.6.1, which must not matter)     (default JDKs: the current JAVA_HOME). Gradle: GRADLE=/path/to/gradle-or-gradlew.
set -euo pipefail
REPO="$(cd "$1" && pwd)"; VER="$2"; shift 2; HERE="$(cd "$(dirname "$0")" && pwd)"
JDKS=("$@"); [ ${#JDKS[@]} -eq 0 ] && JDKS=("${JAVA_HOME:?set JAVA_HOME or pass JDK homes}")
for J in "${JDKS[@]}"; do
  echo "== Maven consumer on $("$J/bin/java" -version 2>&1 | head -1)"
  W="$(mktemp -d)"; cp -R "$HERE/consumer-smoke/maven/." "$W/"
  if [ -n "${CLASH:-}" ]; then python3 - "$W/pom.xml" <<'PY'
import sys
p=sys.argv[1]; s=open(p).read()
dep="".join("    <dependency><groupId>com.dylibso.chicory</groupId><artifactId>%s</artifactId><version>1.6.1</version><scope>test</scope></dependency>\n" % a for a in ("runtime","wasm","wasi","log"))
open(p,"w").write(s.replace("  <dependencies>\n","  <dependencies>\n"+dep,1))
PY
  fi
  ( cd "$W" && JAVA_HOME="$J" mvn -B -Dlethe.repo="file://$REPO" -Dlethe.version="$VER" -Dmaven.repo.local="$W/.m2" test 2>&1 | grep -E "Tests run|ERROR|BUILD|WARNING: " | head -8 || true )
  if [ -n "${GRADLE:-}" ]; then
    echo "== Gradle consumer on $("$J/bin/java" -version 2>&1 | head -1)"
    G="$(mktemp -d)"; cp -R "$HERE/consumer-smoke/gradle/." "$G/"
    ( cd "$G" && JAVA_HOME="$J" "$GRADLE" --no-daemon -Plethe.repo="file://$REPO" -Plethe.version="$VER" ${CLASH:+-Plethe.clash=true} -Dorg.gradle.java.installations.paths="$J" test 2>&1 | grep -E "PASSED|FAILED|BUILD|WARNING: |rror" | head -8 || true )
  fi
done
