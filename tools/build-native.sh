#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Sunbeamforce Limited
# Builds libpg_query (the real PostgreSQL parser as a C library, tag 16-5.2.0) into a shared library per platform and
# places it under lethe-parser-native/native-libs/<jna-platform>/ (git-ignored), where the Maven build bundles it into the jar.
# Usage: [LIBPG_QUERY_TAG=17-6.2.5] tools/build-native.sh [macos] [linux-aarch64] [linux-x86-64]   (default: macos; default tag 16-5.2.0)
# The PostgreSQL major version is the part of the tag before the first dash; libraries go to lethe-parser-native/native-libs/pg<major>/<platform>/.
# Linux: a version script exports only pg_query_*, so two majors can be loaded in one JVM (ELF symbol interposition would otherwise bind the second
# library's internal calls to the first one's).
# macOS: newer SDKs (15.4 and later) declare strchrnul in libc, which clashes with libpg_query's own static copy in src_port_snprintf.c. A -D rename would also rename the SDK's
# declaration, so the build renames the name inside that one file instead (the rename is applied to a fresh copy each time, so it never doubles).
# macOS builds natively (arm64 or x86-64 host). Linux builds run inside a Debian container through Docker: the arm64 one
# natively on Apple Silicon, the x86-64 one under emulation (slow). Linux libraries are glibc builds; a musl (Alpine) build is a later task (M8).
set -euo pipefail
TAG="${LIBPG_QUERY_TAG:-16-5.2.0}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
WORK="${NATIVE_WORK:-$ROOT/lethe-parser-native/native-build}"     # git-ignored scratch
MAJOR="${TAG%%-*}"
OUT="$ROOT/lethe-parser-native/native-libs/pg$MAJOR"
SRC="$WORK/libpg_query-$TAG"
mkdir -p "$WORK" "$OUT"
BUILD_IMAGE="debian@sha256:e67eeead736ff7bbe258ef088bff683635c561b1fcfefad0806c1df4ab49ce0e"   # pinned by digest: the Linux libraries are built in this image
src() {
  [ -d "$SRC" ] || git clone -q --depth 1 --branch "$TAG" https://github.com/pganalyze/libpg_query.git "$SRC"
  # the same one-line patch as tools/wasm/build-wasm.sh: the PL/pgSQL JSON of 16 and 17 leaves out the variable a RETURN names (`//WRITE_INT_FIELD(retvarno)` is
  # commented out upstream); Lethe reads it, so both builds write it and the comparison tests see the same text
  json="$SRC/src/pg_query_json_plpgsql.c"
  if grep -q '//WRITE_INT_FIELD(retvarno);' "$json"; then
    sed -i.bak 's#//WRITE_INT_FIELD(retvarno);#WRITE_INT_FIELD(retvarno, retvarno, retvarno);#' "$json" && rm -f "$json.bak"
  fi
}
targets=("$@"); [ ${#targets[@]} -eq 0 ] && targets=(macos)
for t in "${targets[@]}"; do
  case "$t" in
    macos)
      src; git -C "$SRC" checkout -q -- src/postgres/src_port_snprintf.c && sed -i '' 's/strchrnul/pg_query_strchrnul/g' "$SRC/src/postgres/src_port_snprintf.c"
      arch="$(uname -m)"; plat="darwin-aarch64"; [ "$arch" = "x86_64" ] && plat="darwin-x86-64"
      ( cd "$SRC" && { make -j8 libpg_query.a > build.log 2>&1 || { echo "make failed; last lines of build.log:"; tail -40 build.log; exit 1; }; } && cc -dynamiclib -o libpg_query.dylib -Wl,-all_load libpg_query.a )
      mkdir -p "$OUT/$plat" && cp "$SRC/libpg_query.dylib" "$OUT/$plat/libpg_query.dylib"; echo "built $OUT/$plat/libpg_query.dylib" ;;
    linux-aarch64|linux-x86-64)
      src; dplat="linux/arm64"; [ "$t" = "linux-x86-64" ] && dplat="linux/amd64"
      docker run --rm --platform "$dplat" -v "$SRC:/src" -w /tmp "$BUILD_IMAGE" bash -c '
        set -e; apt-get update -qq >/dev/null && apt-get install -y -qq build-essential git >/dev/null
        rm -rf /tmp/b && cp -r /src /tmp/b && cd /tmp/b && make clean >/dev/null 2>&1 || true
        make -j4 libpg_query.a > build.log 2>&1 || { echo "make failed; last lines of build.log:"; tail -40 build.log; exit 1; }
        printf "{ global: pg_query_*; local: *; };\n" > exports.map
        gcc -shared -o libpg_query.so -Wl,--version-script=exports.map -Wl,-Bsymbolic -Wl,--whole-archive libpg_query.a -Wl,--no-whole-archive
        cp libpg_query.so /src/libpg_query.'"$t"'.so'
      mkdir -p "$OUT/$t" && mv "$SRC/libpg_query.$t.so" "$OUT/$t/libpg_query.so"; echo "built $OUT/$t/libpg_query.so" ;;
    *) echo "unknown target $t"; exit 2 ;;
  esac
done
