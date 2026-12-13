# lethe-engine

**Database engine.** Storage, MVCC transactions up to SERIALIZABLE, locks, types, catalogs and a PL/pgSQL interpreter, behaving like PostgreSQL 16 and 17.

An implementation module: everything in it is internal and may change in any release. Depend on `lethe-junit`, a starter or `lethe-server` instead. See [What Lethe is not](../docs/guides/what-lethe-is-not.md).

Published. Part of [Lethe](https://github.com/sunbeamforce/lethe), a PostgreSQL-compatible database for tests on the JVM (Apache-2.0, experimental). Not affiliated with or endorsed by the PostgreSQL project.
