#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Sunbeamforce Limited
# Exports a commit as a fresh single-commit repository under the public identity (P4): tracked files only, no history, no ignored files.
# Usage: tools/make-public-tree.sh <commit> <target-dir> [--date "2026-12-09T12:00:00Z"]   (target must not exist). Nothing is pushed and no tag is created.
# Paths listed in tools/public-tree-exclude.txt (one per line, directory or file, relative to the repository root) are left out.
set -euo pipefail
COMMIT="${1:?commit}"; TARGET="${2:?target dir}"; shift 2
DATE="$(date -u +%Y-%m-%dT%H:%M:%SZ)"; [ "${1:-}" = "--date" ] && DATE="$2"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
[ ! -e "$TARGET" ] || { echo "target $TARGET exists"; exit 1; }
mkdir -p "$TARGET"
git -C "$ROOT" archive --format=tar "$COMMIT" | tar -x -C "$TARGET"
git -C "$ROOT" show "$COMMIT:tools/public-tree-exclude.txt" 2>/dev/null | grep -v '^#' | grep -v '^$' | while read -r p; do rm -rf "${TARGET:?}/$p"; done || true
python3 "$ROOT/tools/public-tree-rewrite.py" "$TARGET"
cd "$TARGET"
export GIT_AUTHOR_NAME="Sunbeamforce Limited" GIT_AUTHOR_EMAIL="opensource@sunbeamforce.com" GIT_COMMITTER_NAME="Sunbeamforce Limited" GIT_COMMITTER_EMAIL="opensource@sunbeamforce.com"
export GIT_AUTHOR_DATE="$DATE" GIT_COMMITTER_DATE="$DATE"
git init -q -b main
git add -A
git commit -q -m "Lethe: a PostgreSQL-compatible in-memory database for application tests on the JVM"
echo "exported $(git rev-parse --short HEAD) from $(git -C "$ROOT" rev-parse --short "$COMMIT"): $(git ls-files | wc -l | tr -d ' ') files in $TARGET"
