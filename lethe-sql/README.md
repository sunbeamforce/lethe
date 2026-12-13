# lethe-sql

**SQL parser.** PostgreSQL's own parser (libpg_query 16 and 17) compiled to WebAssembly and run in pure Java, with the syntax tree built from it. The WebAssembly runtime (Chicory) is embedded and relocated inside the jar, so it cannot clash with another version in your build.

Public: the `ParserBackend` interface and its result types `ParserResult`, `ParserError` and `ParserResourceException`; the rest is internal. See [The parser and the JVM](../docs/guides/using-lethe-in-tests.md#the-parser-and-the-jvm).

Published. Part of [Lethe](https://github.com/sunbeamforce/lethe), a PostgreSQL-compatible database for tests on the JVM (Apache-2.0, experimental). Not affiliated with or endorsed by the PostgreSQL project.
