# 0012. Distribution beyond the JVM (D10)

- Status: **accepted** by the maintainer on 2026-12-04 as recommended
- Date: 2026-12-04
- Decides: D10

## Decision (recommended)
Defer. Keep the design open: the engine core stays free of reflection-heavy and JVM-only tricks so a GraalVM native-image or a Docker image of the pgwire server can be produced at M9. The pgwire server (D1) is the path for other languages; no per-language wrappers before M9. The native parser library (ADR 0006) must be built for the same platforms as any native-image artifact.

## Consequences
No work now beyond avoiding choices that would block native-image (classpath scanning, runtime bytecode generation in the engine).
