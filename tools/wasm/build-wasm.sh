#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Sunbeamforce Limited
# Builds libpg_query (the real PostgreSQL parser as a C library) as a standalone WebAssembly module per PostgreSQL major, with emscripten in
# Docker, and writes lethe-sql/src/main/resources/lethe/wasm/pg<major>.wasm plus MANIFEST.txt (source commit, tool image, SHA-256).
# Usage: tools/wasm/build-wasm.sh [16] [17] [18] [19]      (default: all). Needs Docker. Nothing is downloaded except the pinned image, the pinned libpg_query commits
# and, for 19, the PostgreSQL 19.0 source tarball (checked against its published SHA-256).
# 16 and 17 build from upstream's release tags. Upstream has no release for 18 (only the branch 18-latest, pinned here by commit) and nothing for 19:
# 19 is upstream's own extraction method run on the PostgreSQL 19.0 tarball, with the changes listed in tools/wasm/pg19/prepare.sh.
#   --check   rebuild and compare with the committed modules instead of replacing them (exit 1 on a difference).
# Why the odd steps (measured in docs/compat/wasm-parser-spike-2026-12-08.md): splitgram.py splits the bison action switch into functions that
# fit the JVM's 64 KB method limit, and the link runs at -O1 because binaryen's -O2 inlines the parser back into one huge function. Without both the
# build-time compiler leaves the parser interpreted and 20x slower.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"; ROOT="$(cd "$HERE/../.." && pwd)"
OUT="$ROOT/lethe-sql/src/main/resources/lethe/wasm"; WORK="${WASM_WORK:-$HERE/work}"
IMAGE="emscripten/emsdk@sha256:af45409f3199d88db4b1b03af0098532c8fb33a375ac257463eeb0a622870d06"   # emscripten 3.1.74
tag_of() { case "$1" in 16) echo 16-5.2.0;; 17) echo 17-6.2.5;; 18) echo 18-latest;; 19) echo 18-latest;; esac; }   # bash 3.2 (macOS) has no associative arrays
commit_of() { case "$1" in 16) echo fce106abf41205e5d0db47bea7de44ad1e36f7a5;; 17) echo c2c27b1e5b13584b594e5dee082f9d007b5e721b;; 18|19) echo f3e67f6379839d72ae095aebce87c0b075cbc5ff;; esac; }
check=0; majors=()
for a in "$@"; do case "$a" in --check) check=1;; 16|17|18|19) majors+=("$a");; *) echo "unknown argument $a"; exit 2;; esac; done
[ ${#majors[@]} -eq 0 ] && majors=(16 17 18 19)
mkdir -p "$OUT" "$WORK"; rc=0; tmpmanifest="$(mktemp)"
for m in "${majors[@]}"; do
  tag="$(tag_of "$m")"; commit="$(commit_of "$m")"
  case "$m" in 18|19) src="$WORK/libpg_query-$tag-pg$m";; *) src="$WORK/libpg_query-$tag";; esac
  [ -d "$src/.git" ] || git clone -q --branch "$tag" https://github.com/pganalyze/libpg_query.git "$src"
  git -C "$src" reset -q --hard && git -C "$src" clean -q -fdx          # a work tree left by an earlier build (the 19 port edits it) must not block the checkout
  case "$m" in 18|19) git -C "$src" checkout -q "$commit";; esac          # a branch moves: the commit is what is pinned
  [ "$(git -C "$src" rev-parse HEAD)" = "$commit" ] || { echo "$tag is not at the pinned commit $commit"; exit 1; }
  [ "$m" = 19 ] && "$HERE/pg19/prepare.sh" "$src" "$WORK"
  cp "$HERE/lethe_wasm.c" "$src/"
  # wasm32 has a 32-bit long: FETCH ALL (howMany = LONG_MAX) would become 2147483647, the same as the literal FETCH 2147483647. LONG_MIN (-2147483648) is
  # unreachable from any literal, and WasmParser maps it back to 9223372036854775807 so both backends return identical text.
  hdr="$src/src/postgres/include/nodes/parsenodes.h"
  sed -i.bak 's/^#define FETCH_ALL\tLONG_MAX/#define FETCH_ALL\tLONG_MIN/' "$hdr" && rm -f "$hdr.bak"; grep -q "FETCH_ALL.LONG_MIN" "$hdr" || { echo "FETCH_ALL patch did not apply"; exit 1; }
  # the PL/pgSQL JSON of 16 and 17 leaves out the variable a RETURN or RETURN NEXT names (`//WRITE_INT_FIELD(retvarno)` is commented out upstream); 18 and later write it
  json="$src/src/pg_query_json_plpgsql.c"
  if grep -q '//WRITE_INT_FIELD(retvarno);' "$json"; then
    sed -i.bak 's#//WRITE_INT_FIELD(retvarno);#WRITE_INT_FIELD(retvarno, retvarno, retvarno);#' "$json" && rm -f "$json.bak"
    grep -q '^	WRITE_INT_FIELD(retvarno, retvarno, retvarno);' "$json" || { echo "retvarno patch did not apply"; exit 1; }
  fi
  gram="$src/src/postgres/src_backend_parser_gram.c"; cp "$gram" "$WORK/gram-pg$m.orig.c"
  python3 "$HERE/splitgram.py" "$WORK/gram-pg$m.orig.c" "$gram" 100
  docker run --rm --platform linux/amd64 -v "$src:/src" -w /src "$IMAGE" bash -c '
    set -e
    emmake make -j8 libpg_query.a CFLAGS_OPT_LEVEL=-O2 >/tmp/build.log 2>&1 || { tail -30 /tmp/build.log; exit 1; }
    emcc -O1 lethe_wasm.c libpg_query.a -I. -o lethe.wasm --no-entry -sSTANDALONE_WASM -sALLOW_MEMORY_GROWTH \
      -sINITIAL_MEMORY=8388608 -sMAXIMUM_MEMORY=268435456 -sSTACK_SIZE=1048576 \
      -sEXPORTED_FUNCTIONS=_lethe_parse,_lethe_parse_plpgsql,_lethe_free,_malloc,_free -sERROR_ON_UNDEFINED_SYMBOLS=0' 2>&1 | { grep -v 'INFO' || true; }
  sum="$(shasum -a 256 "$src/lethe.wasm" | cut -d' ' -f1)"
  extra=""; [ "$m" = 19 ] && extra=" postgresql=19.0 port=tools/wasm/pg19"          # 19 is upstream's method applied to the 19.0 source, see prepare.sh
  echo "pg$m.wasm sha256=$sum libpg_query=$tag commit=$commit image=$IMAGE$extra" >> "$tmpmanifest"
  if [ $check -eq 1 ]; then
    [ "$sum" = "$(shasum -a 256 "$OUT/pg$m.wasm" | cut -d' ' -f1)" ] && echo "pg$m.wasm: identical" || { echo "pg$m.wasm: DIFFERENT ($sum)"; rc=1; }
  else cp "$src/lethe.wasm" "$OUT/pg$m.wasm"; chmod 644 "$OUT/pg$m.wasm"; echo "built $OUT/pg$m.wasm ($(wc -c < "$OUT/pg$m.wasm") bytes)"; fi
done
if [ $check -eq 0 ]; then
  { [ -f "$OUT/MANIFEST.txt" ] && grep -v -E "^pg($(IFS='|'; echo "${majors[*]}"))\.wasm " "$OUT/MANIFEST.txt" || true; cat "$tmpmanifest"; } | sort > "$OUT/MANIFEST.txt.new"; mv "$OUT/MANIFEST.txt.new" "$OUT/MANIFEST.txt"
fi
rm -f "$tmpmanifest"; exit $rc
