# Security policy

## What Lethe is, and is not
Lethe is a **database for automated tests**. It is not a security boundary and must not hold production data or be exposed to untrusted networks:
* The server listens on the loopback interface by default and uses `trust` authentication: any user name is accepted and a password is only checked for roles that were created with one (test behaviour, not protection). Do not bind it to a public address.
* Roles, privileges and row-level security are emulated so that test code behaves like it does on PostgreSQL; they are not a hardened implementation and are not audited.
* The default SQL parser is the real PostgreSQL parser running as WebAssembly inside the JVM's sandbox (no native code). The optional module `lethe-parser-native` loads native libraries into the JVM; use it only if you accept that, and keep the cache directory (`~/.cache/lethe/natives` or `-Dlethe.native.dir`) writable only by you (Lethe verifies a SHA-256 of what it loads from there and creates it owner-only).
* Lethe makes no network connections of its own and sends no telemetry.

## Supported versions

| Version | Supported |
|---|---|
| 0.1.x | :white_check_mark: |
| older | :x: |

Until 1.0 only the latest release receives fixes (0.x means experimental).

## Verifying releases
Artifacts published to Maven Central are signed with this OpenPGP key (RSA 4096, created 2026-12-12, expires 2028-12-11):

```
61AE E2DB 8A1A 3DBB BA15  7938 6250 F0F6 B8E4 4C09
Sunbeamforce Limited (Lethe release signing) <opensource@sunbeamforce.com>
```

The public key is in [KEYS](KEYS) and on `keyserver.ubuntu.com` and `keys.openpgp.org`. To verify a downloaded artifact: `gpg --import KEYS`, then `gpg --verify <artifact>.asc <artifact>`, and check that the fingerprint printed matches the one above. If the key is ever revoked or replaced, this page and `KEYS` are updated first.

## Reporting a vulnerability
To report a vulnerability, use either of these (do not open a public issue):

* [Privately report a vulnerability on GitHub](https://github.com/sunbeamforce/lethe/security/advisories/new) (GitHub's private reporting feature; the report stays visible only to the maintainers until a fix is published);
* send an email to **opensource@sunbeamforce.com**.

Please include what you found, the version, and a minimal way to reproduce it. You will get an acknowledgement within five working days and a fix or a reasoned answer within 30 days. We credit reporters who wish it. We practise coordinated disclosure: we ask you not to publish details before a fix is released or 90 days have passed, whichever comes first; fixes are announced as GitHub security advisories with a CVE where one applies.

Issues of interest include: code execution or file access beyond what the documented options allow (for example through `COPY`, large objects or extension loading), the native library loading path, and a crafted statement that crashes the JVM or makes the parser consume unbounded memory (the WebAssembly parser limits an instance to 256 MB).

## Cryptography
What Lethe contains, so that you can judge for yourself: the SQL functions `md5()`, `sha224()` to `sha512()` and pgcrypto's `digest()` (hashing through the JDK's `MessageDigest`); password verification for roles with passwords (MD5 and SCRAM-SHA-256, that is HMAC-SHA-256 and PBKDF2 through the JDK); `gen_random_bytes()`, `gen_random_uuid()` and the cancel-request key (the JDK's `SecureRandom`); and a SHA-256 check of the optional native library cache. **Lethe implements no encryption or decryption of data, no TLS (the server declines SSL and GSS requests), no public-key operations and no PGP or `encrypt()` functions.** All primitives come from the Java runtime you run it on. We have made no export classification statement or government notification; if you redistribute Lethe in a context where export rules apply, check the rules that apply to you.
