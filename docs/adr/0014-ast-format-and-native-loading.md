# 0014. AST format and native-library loading (M1.1)

- Status: accepted
- Date: 2026-12-04
- Decides: the "AST format" and packaging points of ADR 0006 / M1 plan decision 2. Evidence: `docs/compat/m1-1-parser-binding-2026-12-04.md`, spike commit `ed8f037`.

## Context
ADR 0006 chose libpg_query through JNA and left the AST format (protobuf typed tree versus JSON tree) to an M1.1 spike. The spike measured the cost in a fresh JVM, because G0 criterion 2 allows the whole engine at most about 340 ms of cold start (3x H2's 114 ms).

## Decision
1. **AST format: libpg_query's JSON parse tree, read with our own small JSON reader, converted into our own typed AST for the supported subset.** The protobuf route (typed generated classes, 256 node types) is rejected for M1.
2. **Native loading: unpack JNA's `jnidispatch` and `libpg_query` once into a persistent per-user cache keyed by library versions, and point JNA at it before it initialises** (`NativeLibraries`). A custom JNI shim instead of JNA stays a later option.
3. Library modules keep targeting Java 17 and use JNA (no JDK 22 native-call API).

## Evidence (macOS arm64, JDK 21, fresh JVM, medians of repeated runs)
| | cold cost |
|---|---|
| JNA default: unpack jnidispatch from the jar every start | about 180 ms before our library is touched |
| JNA with persistent cache | JNA init about 30 ms, native load about 44 ms in total |
| first parse, JSON tree | about 15 ms |
| first parse, protobuf full runtime | 130-230 ms |
| first parse, protobuf lite runtime | 70-210 ms |
| steady state per full pass of 344 statements | JSON 4-5 ms, protobuf 12-17 ms (decode only: Jackson tree 3.1 ms, protobuf typed 1.5 ms) |
Also: protobuf adds a 111 KB proto copy, about 14 MB of generated Java (577 classes in lite, 1155 in full), a build-time `protoc` dependency and a plugin. Jackson was ruled out as the JSON reader because its first `ObjectMapper` plus `readTree` costs **144-182 ms** in a fresh JVM (measured, 3 runs); our 150-line reader costs **1-3 ms** on the first call and about **3 microseconds per statement** afterwards (measured, 3 runs, 344 trees of about 740 characters). The very first run on a machine pays about 330 ms once to unpack.

## Consequences
- Parser path cost in a fresh JVM is about 60 ms (load plus first parse), leaving room inside the 340 ms budget.
- The analyzer works from `Json` trees and must convert them into an engine-owned AST (a hand-written visitor); this is more code than using generated protobuf accessors but decouples the engine from libpg_query's node set. Mapping errors are caught by the differential tests.
- Native code is loaded from `~/.cache/lethe/natives/<versions>/<platform>`, which is as trustworthy as the user's home; documented in the library docs before release (M8). Linux libraries are glibc builds; musl is M8.
- Revisit (new ADR) if profiling at the end of M1 shows JSON conversion cost, if GraalVM native image is pursued (D10), or if the cold-start budget has slack that makes protobuf ergonomics worth 100 ms.
