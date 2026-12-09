#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Sunbeamforce Limited
# Link at -O1 on purpose: binaryen at -O2 inlines yyparse into raw_parser and the result is too large for the JVM compiler (interpreted, 20x slower)
# Builds libpg_query (tag $1, default 16-5.2.0) to a standalone WebAssembly module with emscripten in Docker: build.sh [tag]
# Spike only (2026-12-08): see docs/compat/wasm-parser-spike-2026-12-08.md. Output: ./out/lethe-<tag>.wasm
set -e
TAG="${1:-16-5.2.0}"; HERE="$(cd "$(dirname "$0")" && pwd)"; W="$HERE/work-$TAG"; mkdir -p "$HERE/out"
[ -d "$W" ] || git clone -q --depth 1 --branch "$TAG" https://github.com/pganalyze/libpg_query.git "$W"
cp "$HERE/lethe_wasm.c" "$W/"
# Split the bison action switch (one function too large for the bytecode compiler) into ~100-case functions
[ -f "$W/src/postgres/src_backend_parser_gram.c.orig" ] || cp "$W/src/postgres/src_backend_parser_gram.c" "$W/src/postgres/src_backend_parser_gram.c.orig"
python3 "$HERE/splitgram.py" "$W/src/postgres/src_backend_parser_gram.c.orig" "$W/src/postgres/src_backend_parser_gram.c" 100
docker run --rm --platform linux/amd64 -v "$W:/src" -w /src emscripten/emsdk:3.1.74 bash -c '
  set -e
  emmake make -j8 libpg_query.a CFLAGS_OPT_LEVEL=-O2 >/tmp/build.log 2>&1 || { tail -30 /tmp/build.log; exit 1; }
  emcc -O1 lethe_wasm.c libpg_query.a -I. -o lethe.wasm --no-entry -sSTANDALONE_WASM -sALLOW_MEMORY_GROWTH -sINITIAL_MEMORY=33554432 \
    -sEXPORTED_FUNCTIONS=_lethe_parse,_lethe_free,_malloc,_free -sERROR_ON_UNDEFINED_SYMBOLS=0'
cp "$W/lethe.wasm" "$HERE/out/lethe-$TAG.wasm"; ls -la "$HERE/out/lethe-$TAG.wasm"
