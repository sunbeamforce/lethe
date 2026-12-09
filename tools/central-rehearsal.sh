#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Sunbeamforce Limited
# Rehearses the Central upload without touching Central: runs the real publishing plugin (-Prelease,central) against a mock Portal on localhost, captures the bundle it
# would upload, and validates it (tools/validate-bundle.py). Usage: tools/central-rehearsal.sh [version] [--signed]   (--signed: sign with MAVEN_GPG_KEY/MAVEN_GPG_PASSPHRASE)
# Why: the plugin ignores maven.deploy.skip, so only a captured bundle shows what would really be published (it once contained four project-internal modules).
set -euo pipefail
VER="${1:-0.1.0}"; SIGNED=""; [ "${2:-}" = "--signed" ] && SIGNED="--signed"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"; W="$(mktemp -d)"; PORT=$((20000 + RANDOM % 20000))
cat > "$W/settings.xml" <<XML
<settings><servers><server><id>central</id><username>rehearsal</username><password>rehearsal</password></server></servers></settings>
XML
python3 "$ROOT/tools/mock-portal.py" "$PORT" "$W/bundle.zip" 2> "$W/portal.log" & PID=$!
trap 'kill $PID 2>/dev/null || true' EXIT
sleep 1
GPG=true; [ -n "$SIGNED" ] && GPG=false
( cd "$ROOT" && mvn -B -s "$W/settings.xml" -Prelease,central -Drevision="$VER" -Dgpg.skip=$GPG -DcentralBaseUrl="http://127.0.0.1:$PORT" -DskipTests clean deploy > "$W/mvn.log" 2>&1 ) || { tail -30 "$W/mvn.log"; exit 1; }
[ -f "$W/bundle.zip" ] || { echo "no bundle was uploaded to the mock Portal"; tail -20 "$W/mvn.log"; exit 1; }
mkdir "$W/bundle" && unzip -q "$W/bundle.zip" -d "$W/bundle"
echo "captured bundle: $(wc -c < "$W/bundle.zip") bytes, $(find "$W/bundle" -type f | wc -l | tr -d ' ') files"
python3 "$ROOT/tools/validate-bundle.py" "$W/bundle" $SIGNED
