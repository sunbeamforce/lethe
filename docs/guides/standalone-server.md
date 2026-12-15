# Running Lethe as a standalone server

Besides the JUnit extension and the Spring starter, Lethe is a PostgreSQL wire-protocol server you can start yourself, for example to point a tool or another process at it. It listens on the loopback interface only.

```
java -cp <classpath> com.sunbeamforce.lethe.server.MainKt [port]
```

The default port is 5433. The classpath is `lethe-server` and its dependencies (`lethe-engine`, `lethe-sql`, Kotlin's standard library). The simplest way to get it is to let Maven print it for a project that depends on `lethe-server`:

```
mvn dependency:build-classpath -Dmdep.outputFile=cp.txt
java -cp "$(cat cp.txt)" com.sunbeamforce.lethe.server.MainKt 5433
```

It prints `Lethe listening on jdbc:postgresql://127.0.0.1:5433/lethe`. Connect with any PostgreSQL driver or client: user `lethe`, no password, database `lethe`. A connection to another database name creates it. Everything lives in memory and is gone when the process ends.

* **Not a security boundary.** Authentication is `trust`; never bind it to a public address or put real data in it ([What Lethe is not](what-lethe-is-not.md), [SECURITY.md](../../SECURITY.md)).
* **In code,** `com.sunbeamforce.lethe.server.LetheServer` (port, bind address, auto-create databases) and `EmbeddedLethe` are public ([API](../api.md)).
* **Choose the PostgreSQL version** with `-Dlethe.postgres.version=17` (16 to 19; default 19; one version per JVM). Text ordering is `en_US`-like unless you pass `-Dlethe.collation=C`. See [compatibility and versioning](compatibility-and-versioning.md).
