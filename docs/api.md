# Supported API (0.x, experimental)

Only the declarations below are public. Everything else is Kotlin `internal`: the whole of `lethe-engine` and, apart from the parser interface below, `lethe-sql` (they are implementation modules; depend on them only through the modules below), and anything not listed here. The build enforces it: the Kotlin compiler runs in strict explicit-API mode on `lethe-sql`, `lethe-parser-native`, `lethe-engine`, `lethe-server` and `lethe-junit`, so a new public declaration needs an explicit `public` and a review. Tooling modules in this repository (`lethe-bench`, `lethe-capture`, `lethe-conformance`) read the internals as friend modules; they are not published.

## Java and Kotlin classes (package `com.sunbeamforce.lethe`)

| Module | Public declarations |
|---|---|
| `lethe-server` | `server.LetheServer` (constructor `(port, bindAddress, autoCreateDatabases)`, `port`, `jdbcUrl`, `close()`), `server.EmbeddedLethe` (`databaseName`, `port`, `jdbcUrl`, `username`, `password`, `isMarked`, `markMigrated()`, `reset()`, `close()`), `server.MainKt.main` (standalone server) |
| `lethe-junit` | `junit.LetheTest` (annotation), `junit.LetheExtension`, `junit.Lethe` (`jdbcUrl()`, `username()`, `password()`, `connection()`, `markMigrated()`) |
| `lethe-sql` | `ParserBackend` (the parser interface, implemented by the default WebAssembly parser and by `lethe-parser-native`), `ParserResult`, `ParserError`, `ParserResourceException` (the rest of the module is internal) |
| `lethe-parser-native` | `parser.nativelib.NativeParser` (found through `ServiceLoader`; select with `-Dlethe.parser=native`) |
| `lethe-spring-test` | `spring.LetheTestExecutionListener` (registered through `spring.factories`) |
| `lethe-spring-boot-starter`, `lethe-spring-boot4-starter` | the auto-configuration (`spring.boot.LetheAutoConfiguration`, `LetheEnvironmentPostProcessor`): not meant to be called, configured by the properties below |

## Spring properties

`lethe.enabled` (default `true`), `lethe.database` (database name, default `lethe`), `lethe.reset-between-tests` (default `true`).

## System properties

Stable (documented behaviour, kept in 0.x): `lethe.explain=approximate` (best-effort EXPLAIN instead of refusing), `lethe.privileges=off`, `lethe.tableLocks=off`, `lethe.layout=off` (switch off the matching model for legacy tests), `lethe.auth=password`, `lethe.parser` (`wasm`, the default, or `native`; the native parser needs the module `lethe-parser-native` and on JDK 24 and later `--enable-native-access=ALL-UNNAMED`; an unavailable choice is an error, never a silent fallback), `lethe.parser.pool` (maximum parser instances, default the CPU count up to 4; about 8 MB of heap each), `lethe.parser.cache=false` (turn the parse cache off), `lethe.native.dir` (where the native parser library is unpacked; native parser only), `lethe.postgres.version` (`16` or `17`, or a minor such as `17.12`; default 16; it selects the parser, the version rules and what `server_version`, `server_version_num` and `version()` report; **one version per JVM**: the setting is read when the engine starts and the privilege and parsing rules use the JVM-wide value).

Debugging and tuning, **may change or disappear without notice**: `lethe.trace`, `lethe.ssi.*`, `lethe.planner.debug`, `lethe.explain.debug`, `lethe.explain.margin`, `lethe.explain.hashmargin`, `lethe.explain.memo`, `lethe.explain.scanmargin`, `lethe.explain.bias`, `lethe.servepg`, `lethe.oracle` (test harness).

## Compatibility promise

While the version is `0.x`, minor releases may change anything, including this list; the changelog says what changed. From `1.0`, the list above is covered by semantic versioning, and a binary-compatibility check in CI guards it.
