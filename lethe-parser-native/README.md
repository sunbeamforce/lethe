# lethe-parser-native

**Optional native parser.** The same parser as a native library (libpg_query through JNA), a little faster per statement and about 40 ms to load. Not needed: the default WebAssembly parser needs no native code.

Add this module and set `-Dlethe.parser=native`. On JDK 24 and later also pass `--enable-native-access=ALL-UNNAMED`. The jar carries the libraries for Linux x86-64 and arm64 and macOS arm64 and x86-64. There is no silent fallback to the other parser. See [Troubleshooting](../docs/guides/troubleshooting.md).

Published. Part of [Lethe](https://github.com/sunbeamforce/lethe), a PostgreSQL-compatible database for tests on the JVM (Apache-2.0, experimental). Not affiliated with or endorsed by the PostgreSQL project.
