# Large objects (`lo_*`, `pg_largeobject`)

Supported: `lo_creat`, `lo_create`, `lo_open`, `lo_close`, `loread`, `lowrite`, `lo_lseek`, `lo_lseek64`, `lo_tell`, `lo_tell64`, `lo_truncate`, `lo_truncate64`, `lo_unlink`, `lo_from_bytea`, `lo_get`, `lo_put`; the catalogs `pg_largeobject_metadata` and `pg_largeobject` (2,048-byte pages); the wire protocol's FunctionCall (fastpath) message for these functions, which the JDBC driver's `LargeObjectManager`, `Blob` and `Clob` on `oid` columns use. Checked against PostgreSQL 16 with the corpus `large-objects` (48 statements, SQLSTATE exact) and with a driver program (`createLO`, `write`, `seek`, `truncate`, `Blob` in a prepared statement, rollback of writes, creates and unlinks).

Rules kept: descriptors belong to the session and end with the transaction; rollback (also to a savepoint) undoes creates, unlinks, writes and truncations; the owner or a superuser may open, write and unlink; a write past the end fills the gap with zeros.

Differences, stated:
* `lo_import` and `lo_export` read and write files on the server and are refused (0A000).
* Data written by a transaction that has not committed is visible to other sessions (the server keeps large object pages as ordinary versioned rows). Access control lists on large objects (`GRANT ... ON LARGE OBJECT`) are not modelled: only the owner and superusers have access.
* `lo_creat` ignores its mode argument, as the server does.
