#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 Sunbeamforce Limited
# Turns a checkout of libpg_query's 18-latest (at the commit build-wasm.sh pins) into a libpg_query for PostgreSQL 19.0, because upstream has no 19 release yet.
# It uses upstream's own method (download the release tarball, patch, extract the parser sources with libclang, generate the node support files) and
# changes only what PostgreSQL 19 made necessary; every change is listed below and none touches the grammar. Needs Docker. Usage: prepare.sh <src> <work>
#   <src>   the libpg_query checkout to convert (modified in place)
#   <work>  a directory for the downloaded tarball
set -euo pipefail
SRC="$1"; WORK="$2"; HERE="$(cd "$(dirname "$0")" && pwd)"
PG_VERSION="19.0"; PG_VERSION_NUM="190000"
PG_TARBALL="$WORK/postgresql-$PG_VERSION.tar.bz2"
PG_SHA256="a89fd70efbad6a08c7dbed8d4872e3af30170d9e5ca9dc7906523be95b4e692d"   # as published beside the tarball on ftp.postgresql.org
[ -f "$PG_TARBALL" ] || curl -fsS -o "$PG_TARBALL" "https://ftp.postgresql.org/pub/source/v$PG_VERSION/postgresql-$PG_VERSION.tar.bz2"
echo "$PG_SHA256  $PG_TARBALL" | shasum -a 256 -c - >/dev/null || { echo "checksum of $PG_TARBALL does not match"; exit 1; }
BASE_HEADER="$(mktemp)"; git -C "$SRC" show HEAD:src/postgres/include/pg_config.h > "$BASE_HEADER"      # the 18 header: macOS configure plus upstream's overrides, proven under emscripten
BASE_GUC="$(mktemp)"; git -C "$SRC" show HEAD:src/postgres/src_backend_utils_misc_guc_tables.c > "$BASE_GUC"

# 1. point upstream's Makefile at the 19.0 tarball, use libclang from the Linux image, and use the one patch that needs adapting
python3 - "$SRC" "$HERE" "$PG_VERSION" "$PG_VERSION_NUM" <<'PY'
import sys, shutil
src, here, ver, num = sys.argv[1:5]
p = src + "/Makefile"; s = open(p).read()
import re
s = re.sub(r"(?m)^PG_VERSION = .*$", "PG_VERSION = " + ver, s); s = re.sub(r"(?m)^PG_VERSION_NUM = .*$", "PG_VERSION_NUM = " + num, s)
old = "curl -o $(PGDIRBZ2) https://ftp.postgresql.org/pub/source/v$(PG_VERSION)/postgresql-$(PG_VERSION).tar.bz2"
assert old in s; s = s.replace(old, "cp /pg.tar.bz2 $(PGDIRBZ2)")
old = "LIBCLANG=/Library/Developer/CommandLineTools/usr/lib/libclang.dylib ruby"
assert old in s; s = s.replace(old, "LIBCLANG=$$(ls /usr/lib/llvm-*/lib/libclang.so.1 | head -1) ruby")
open(p, "w").write(s)
shutil.copy(here + "/04_lexer_comments_as_tokens.patch", src + "/patches/04_lexer_comments_as_tokens.patch")
p = src + "/scripts/extract_source.rb"; s = open(p).read()
old = "      '-I', `xcrun --sdk macosx --show-sdk-path`.strip + '/usr/include',\n"
assert old in s; open(p, "w").write(s.replace(old, "      '-I', '/usr/include',          # Linux; upstream asks xcrun for the macOS SDK\n", 1))
PY

# 2. upstream's extraction and node support generation, in the toolchain image
docker build -q -f "$HERE/Dockerfile.extract" -t lethe-libpg-query-extract:1 "$HERE" >/dev/null
docker run --rm -e LETHE_UID="$(id -u)" -e LETHE_GID="$(id -g)" -v "$SRC:/src" -v "$PG_TARBALL:/pg.tar.bz2:ro" -v "$HERE/extract.sh:/extract.sh:ro" -w /src lethe-libpg-query-extract:1 bash /extract.sh >"$WORK/extract-pg19.log" 2>&1 \
  || { tail -30 "$WORK/extract-pg19.log"; echo "extraction failed (full log: $WORK/extract-pg19.log)"; exit 1; }

# 3. what PostgreSQL 19 needs changed in what was extracted
python3 - "$SRC" "$BASE_HEADER" "$BASE_GUC" "$PG_VERSION" "$PG_VERSION_NUM" <<'PY'
import sys, re
src, base_header, base_guc, ver, num = sys.argv[1:6]
major, minor = ver.split(".")
inc = src + "/src/postgres/include/"
# 3a. configuration: the 18 header (the extraction ran on Linux, whose configure enables instruction set extensions and Linux-only headers the WebAssembly
#     build does not have), with the version values, the macros PostgreSQL 19 introduced that are platform independent, and no CPU extensions
h = open(base_header).read()
for k, v in (("PG_VERSION ", '"%s"' % ver), ("PG_MAJORVERSION ", '"%s"' % major), ("PG_MAJORVERSION_NUM ", major), ("PG_MINORVERSION_NUM ", minor),
             ("PG_VERSION_NUM ", num), ("PG_VERSION_STR ", '"PostgreSQL %s (libpg_query)"' % ver)):
    h, n = re.subn(r"(?m)^(#define " + re.escape(k) + r").*$", lambda m: m.group(1) + v, h); assert n == 1, k
h += """
/* Lethe / WebAssembly: no x86 or Arm instruction set extensions (the portable code paths are used) */
#undef HAVE_X86_64_POPCNTQ
#undef HAVE__GET_CPUID
#undef HAVE__GET_CPUID_COUNT
#undef HAVE__CPUID
#undef HAVE__CPUIDEX
#undef USE_SSE2
#undef USE_NEON
#undef USE_SSE42_CRC32C
#undef USE_SSE42_CRC32C_WITH_RUNTIME_CHECK
#undef USE_ARMV8_CRC32C
#undef USE_AVX512_POPCNT_WITH_RUNTIME_CHECK
#undef USE_AVX512_CRC32C_WITH_RUNTIME_CHECK
#undef USE_SVE_POPCNT_WITH_RUNTIME_CHECK

/* macros PostgreSQL 19's configure added that do not depend on the platform */
#define SIZEOF_INTMAX_T 8
#define HAVE_UCHAR_H 1
"""
open(inc + "pg_config.h", "w").write(h)
# 3b. the settings tables: 19 generates them from a data file and includes the whole generated file, which names thousands of server variables the library does
#     not have; the 18 extraction keeps only the few it needs. 19 made log_min_messages an array with one level per backend type.
g = open(base_guc).read()
old = "__thread int\t\t\tlog_min_messages = WARNING;"
assert old in g; g = g.replace(old, "__thread int\t\t\tlog_min_messages[64] = { [0 ... 63] = WARNING };          /* PostgreSQL 19: one level per backend type */")
open(src + "/src/postgres/src_backend_utils_misc_guc_tables.c", "w").write(g)
# 3c. 19 removed the escape_string_warning and standard_conforming_strings globals (strings are always standard conforming)
p = src + "/src/pg_query_parse.c"; s = open(p).read()
open(p, "w").write("\n".join(l for l in s.split("\n") if "escape_string_warning" not in l and "standard_conforming_strings" not in l))
# 3d. the build leaves out what Lethe never uses and what 19's node types break: the protobuf output (its generated code is not regenerated here), the deparser
#     (written against 18's statement nodes) and the statement type summary
p = src + "/Makefile"; s = open(p).read()
old = "OBJ_FILES := $(SRC_FILES:.c=.o)"
new = ("# Lethe reads the JSON output only\n"
       "SRC_FILES := $(filter-out src/pg_query_outfuncs_protobuf.c src/pg_query_readfuncs_protobuf.c src/postgres_deparse.c src/pg_query_summary_statement_type.c $(UPB_SRC_FILES),$(SRC_FILES))\n" + old)
assert old in s; open(p, "w").write(s.replace(old, new, 1))
PY
