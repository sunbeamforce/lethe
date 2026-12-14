# Third-party notices

Lethe is licensed under the Apache License 2.0 (`LICENSE`, `NOTICE`). The artifacts below are included in, or built into, the released jars. Everything else Lethe depends on at run time is listed with its licence in the generated licence report (`target/licenses`, see `docs/RELEASING.md`). The texts below were copied from the upstream sources named in each section (libpg_query 16-5.2.0 and 17-6.2.5, emscripten 3.1.74) and from https://www.postgresql.org/about/licence/ (checked 2026-12-09).

## libpg_query (the PostgreSQL parser) in `lethe-sql` (as WebAssembly) and `lethe-parser-native` (as native libraries)
Source: https://github.com/pganalyze/libpg_query, tags 16-5.2.0 and 17-6.2.5, and for PostgreSQL 18 the branch 18-latest at the commit recorded in the manifest (upstream has no 18 tag yet); the PostgreSQL 19 module is built with libpg_query's own extraction method from the PostgreSQL 19.0 source tarball (`tools/wasm/pg19`, ADR 0026), because upstream has no 19 release. Commits and checksums are recorded in `lethe-sql/src/main/resources/lethe/wasm/MANIFEST.txt`. Per its README, the PostgreSQL server source it contains is used under the PostgreSQL licence and all other parts under the 3-clause BSD licence. Lethe's build applies one mechanical patch to the generated parser (`tools/wasm/splitgram.py`: splits the action switch into functions) and one constant (`FETCH_ALL`), see `tools/wasm/build-wasm.sh`.

### libpg_query's own licence (3-clause BSD)
```
Copyright (c) 2015, Lukas Fittl <lukas@fittl.com>
Copyright (c) 2016-2023, Duboce Labs, Inc. (pganalyze) <team@pganalyze.com>
All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are met:

* Redistributions of source code must retain the above copyright notice, this
list of conditions and the following disclaimer.

* Redistributions in binary form must reproduce the above copyright notice,
this list of conditions and the following disclaimer in the documentation
and/or other materials provided with the distribution.

* Neither the name of pg_query nor the names of its contributors may be used
to endorse or promote products derived from this software without specific
prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE
LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR
CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF
SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS
INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN
CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE
POSSIBILITY OF SUCH DAMAGE.
```

### PostgreSQL licence (the PostgreSQL server source contained in libpg_query)
Portions Copyright (c) 1996-2026, The PostgreSQL Global Development Group; Portions Copyright (c) 1994, The Regents of the University of California.
```
Permission to use, copy, modify, and distribute this software and its documentation for any purpose, without fee, and without a written agreement is hereby granted, provided that the above copyright notice and this paragraph and the following two paragraphs appear in all copies.

IN NO EVENT SHALL THE UNIVERSITY OF CALIFORNIA BE LIABLE TO ANY PARTY FOR DIRECT, INDIRECT, SPECIAL, INCIDENTAL, OR CONSEQUENTIAL DAMAGES, INCLUDING LOST PROFITS, ARISING OUT OF THE USE OF THIS SOFTWARE AND ITS DOCUMENTATION, EVEN IF THE UNIVERSITY OF CALIFORNIA HAS BEEN ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.

THE UNIVERSITY OF CALIFORNIA SPECIFICALLY DISCLAIMS ANY WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE. THE SOFTWARE PROVIDED HEREUNDER IS ON AN "AS IS" BASIS, AND THE UNIVERSITY OF CALIFORNIA HAS NO OBLIGATIONS TO PROVIDE MAINTENANCE, SUPPORT, UPDATES, ENHANCEMENTS, OR MODIFICATIONS.
```

### Code vendored inside libpg_query
**protobuf-c** (BSD-2-Clause style), `vendor/protobuf-c`:
```
Copyright (c) 2008-2018, Dave Benson and the protobuf-c authors.
All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are
met:

    * Redistributions of source code must retain the above copyright
notice, this list of conditions and the following disclaimer.

    * Redistributions in binary form must reproduce the above
copyright notice, this list of conditions and the following disclaimer
in the documentation and/or other materials provided with the
distribution.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS
"AS IS" AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT
LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR
A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT
OWNER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL,
SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT
LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY
THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
(INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
```
**xxHash** (BSD-2-Clause), `vendor/xxhash`:
```
xxHash - Extremely Fast Hash algorithm
Header File
Copyright (C) 2012-2020 Yann Collet

BSD 2-Clause License (https://www.opensource.org/licenses/bsd-license.php)

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are
met:

   * Redistributions of source code must retain the above copyright
     notice, this list of conditions and the following disclaimer.
   * Redistributions in binary form must reproduce the above
     copyright notice, this list of conditions and the following disclaimer
     in the documentation and/or other materials provided with the
     distribution.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS
"AS IS" AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT
LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR
A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT
OWNER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL,
SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT
LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY
THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
(INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.

You can contact the author at:
  - xxHash homepage: https://www.xxhash.com
```
**strlcpy** from OpenBSD (ISC style), in `src/postgres/src_port_strlcpy.c`:
```
Copyright (c) 1998 Todd C. Miller <Todd.Miller@courtesan.com>

Permission to use, copy, modify, and distribute this software for any
purpose with or without fee is hereby granted, provided that the above
copyright notice and this permission notice appear in all copies.

THE SOFTWARE IS PROVIDED "AS IS" AND THE AUTHOR DISCLAIMS ALL WARRANTIES
WITH REGARD TO THIS SOFTWARE INCLUDING ALL IMPLIED WARRANTIES OF
MERCHANTABILITY AND FITNESS. IN NO EVENT SHALL THE AUTHOR BE LIABLE FOR
ANY SPECIAL, DIRECT, INDIRECT, OR CONSEQUENTIAL DAMAGES OR ANY DAMAGES
WHATSOEVER RESULTING FROM LOSS OF USE, DATA OR PROFITS, WHETHER IN AN
ACTION OF CONTRACT, NEGLIGENCE OR OTHER TORTIOUS ACTION, ARISING OUT OF
OR IN CONNECTION WITH THE USE OR PERFORMANCE OF THIS SOFTWARE.
```

## C library linked into the WebAssembly modules (emscripten 3.1.74, musl libc)
The WebAssembly modules include emscripten's C runtime, which is based on musl libc, and emscripten support code.
**musl libc** (MIT), from `system/lib/libc/musl/COPYRIGHT` of the emscripten distribution (the full list of musl authors is in that file):
```
musl as a whole is licensed under the following standard MIT license:

----------------------------------------------------------------------
Copyright © 2005-2020 Rich Felker, et al.

Permission is hereby granted, free of charge, to any person obtaining
a copy of this software and associated documentation files (the
"Software"), to deal in the Software without restriction, including
without limitation the rights to use, copy, modify, merge, publish,
distribute, sublicense, and/or sell copies of the Software, and to
permit persons to whom the Software is furnished to do so, subject to
the following conditions:

The above copyright notice and this permission notice shall be
included in all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND,
EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF
MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT.
IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY
CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT,
TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE
SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
----------------------------------------------------------------------
```
**Emscripten** (MIT and University of Illinois/NCSA Open Source licence, at the user's choice; the MIT text is reproduced):
```
==============================================================================

Copyright (c) 2010-2014 Emscripten authors, see AUTHORS file.

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in
all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
THE SOFTWARE.
```

## Chicory (WebAssembly runtime for the JVM), embedded in `lethe-sql`
`com.dylibso.chicory:runtime`, `wasm`, `wasi` and `log` 1.7.5, Apache License 2.0 (text in `LICENSE`), https://github.com/dylibso/chicory. The `lethe-sql` jar contains these classes **embedded and relocated** to the package `com.sunbeamforce.lethe.sql.internal.chicory`, so that no other Chicory on a consumer's class path can conflict with it; the jar's POM therefore names no Chicory dependency. Chicory's jars carry no NOTICE file of their own. The build-time compiler plugin (`chicory-compiler-maven-plugin`, with ASM) generates the parser classes and is not part of the released jars; the generated classes call the relocated runtime.

## JNA, `lethe-parser-native` run time dependency
`net.java.dev.jna:jna` 5.18.1, available under the Apache License 2.0 or the LGPL 2.1 at the user's choice; Lethe uses it under the Apache License 2.0.

## Kotlin standard library
`org.jetbrains.kotlin:kotlin-stdlib`, Apache License 2.0, https://kotlinlang.org.

## Test corpus material in this repository (`lethe-bench/corpus/`), not part of any released jar
Spring Batch, Spring Session JDBC and Quartz schema scripts and Spring PetClinic Postgres scripts, Apache License 2.0; sources, versions and checksums in `lethe-bench/corpus/MANIFEST.md`; each file carries the licence notice of its origin (see `lethe-bench/corpus/NOTICE`).

## Material quoted in the evidence files (not part of any released jar)
`docs/compat/raw/parser-spike-*` quote short statement excerpts (and counts) from the PostgreSQL regression-test-derived examples published in antlr/grammars-v4 (`sql/postgresql/examples`; PostgreSQL licence, text above): the example files themselves are not stored. `docs/compat/raw/` also holds raw output of the benchmark tools run against H2, Testcontainers, zonky embedded-postgres and pglite4j (measurements only).

## Not bundled, used only as benchmark or test targets
H2 (MPL-2.0 / EPL-1.0), Testcontainers (MIT), zonky embedded-postgres (Apache-2.0), pglite4j (Apache-2.0), pgjdbc (BSD-2-Clause), Hibernate ORM 7 (Apache-2.0, per the LICENSE of the source used as evidence; earlier major lines were LGPL-2.1), Flyway (Apache-2.0), Liquibase 4.x (Apache-2.0), JSqlParser and ANTLR (spike only). See ADR 0004 for versions and checksums.
