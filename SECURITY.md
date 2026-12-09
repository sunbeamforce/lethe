# Security policy

## What Lethe is, and is not
Lethe is a **database for automated tests**. It is not a security boundary and must not hold production data or be exposed to untrusted networks:
* The server listens on the loopback interface by default and uses `trust` authentication: any user name is accepted and a password is only checked for roles that were created with one (test behaviour, not protection). Do not bind it to a public address.
* Roles, privileges and row-level security are emulated so that test code behaves like it does on PostgreSQL; they are not a hardened implementation and are not audited.
* The default SQL parser is the real PostgreSQL parser running as WebAssembly inside the JVM's sandbox (no native code). The optional module `lethe-parser-native` loads native libraries into the JVM; use it only if you accept that, and keep the cache directory (`~/.cache/lethe/natives` or `-Dlethe.native.dir`) writable only by you (Lethe verifies a SHA-256 of what it loads from there and creates it owner-only).
* Lethe makes no network connections of its own and sends no telemetry.

## Supported versions
Until 1.0 only the latest release receives fixes (0.x means experimental).

## Reporting a vulnerability
Please report privately to **opensource@sunbeamforce.com** (do not open a public issue): what you found, the version, and a minimal way to reproduce it. You will get an acknowledgement within five working days and a fix or a reasoned answer within 30 days. We credit reporters who wish it.

Issues of interest include: code execution or file access beyond what the documented options allow (for example through `COPY`, large objects or extension loading), the native library loading path, and a crafted statement that crashes the JVM or makes the parser consume unbounded memory (the WebAssembly parser limits an instance to 256 MB).

## Cryptography
Lethe contains no cryptography of its own beyond emulating PostgreSQL's SQL-level functions (for example `md5()`, `sha256()`, `gen_random_uuid()`) and the SHA-256 check of the native library cache. *Export classification wording is to be confirmed by the owner's lawyer before the first release.*
