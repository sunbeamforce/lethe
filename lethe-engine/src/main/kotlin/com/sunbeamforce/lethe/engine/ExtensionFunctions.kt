// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import java.security.MessageDigest
import java.util.UUID

/** Functions that need no extension (`gen_random_uuid`, `encode`, `decode`, SHA-2) and those that exist once their extension is created (uuid-ossp, pgcrypto). */
internal object ExtensionFunctions {
    private fun installed(ext: String) = PlScopes.session.get()?.db?.extensions?.containsKey(ext) == true
    private val hex = "0123456789abcdef"

    private fun noFn(name: String, args: List<Bound>): Nothing =
        throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist").also { it.hint = "No function matches the given name and argument types. You might need to add explicit type casts." }

    private fun nameUuid(namespace: UUID, name: String, algorithm: String, version: Int): UUID {
        val md = MessageDigest.getInstance(algorithm)
        md.update(java.nio.ByteBuffer.allocate(16).putLong(namespace.mostSignificantBits).putLong(namespace.leastSignificantBits).array())
        val h = md.digest(name.toByteArray(Charsets.UTF_8))
        h[6] = ((h[6].toInt() and 0x0f) or (version shl 4)).toByte(); h[8] = ((h[8].toInt() and 0x3f) or 0x80).toByte()
        val bb = java.nio.ByteBuffer.wrap(h.copyOf(16)); return UUID(bb.long, bb.long)
    }

    fun call(a: Analyzer, name: String, args: List<Bound>): Bound? {
        fun arity(vararg n: Int) { if (args.size !in n) noFn(name, args) }
        fun text(i: Int) = a.coerce(args[i], Text)
        return when (name) {
            "gen_random_uuid" -> { arity(0); BCall(Uuid, emptyList(), false, name) { _, _ -> UUID.randomUUID() } }
            "encode" -> { arity(2); BCall(Text, listOf(a.coerce(args[0], Bytea), text(1)), true, name) { v, _ ->
                val b = v[0] as ByteArray
                when ((v[1] as String).lowercase()) {
                    "hex" -> buildString { for (x in b) { append(hex[(x.toInt() shr 4) and 15]); append(hex[x.toInt() and 15]) } }
                    "base64" -> java.util.Base64.getMimeEncoder(76, "\n".toByteArray()).encodeToString(b)
                    "escape" -> buildString { for (x in b) { val c = x.toInt() and 0xff; if (c == '\\'.code) append("\\\\") else if (c < 32 || c > 126) append("\\%03o".format(c)) else append(c.toChar()) } }
                    else -> throw PgException(SqlState.INVALID_PARAMETER_VALUE, "unrecognized encoding: \"${v[1]}\"")
                } } }
            "decode" -> { arity(2); BCall(Bytea, listOf(text(0), text(1)), true, name) { v, _ ->
                val s = v[0] as String
                when ((v[1] as String).lowercase()) {
                    "hex" -> { if (s.length % 2 != 0) throw PgException("22023", "invalid hexadecimal data: odd number of digits"); ByteArray(s.length / 2) { i -> ((hex.indexOf(s[2 * i].lowercaseChar()).also { if (it < 0) throw PgException("22023", "invalid hexadecimal digit: \"${s[2 * i]}\"") } shl 4) or hex.indexOf(s[2 * i + 1].lowercaseChar()).also { if (it < 0) throw PgException("22023", "invalid hexadecimal digit: \"${s[2 * i + 1]}\"") }).toByte() } }
                    "base64" -> java.util.Base64.getMimeDecoder().decode(s)
                    "escape" -> { val out = java.io.ByteArrayOutputStream(); var i = 0
                        while (i < s.length) {
                            val c = s[i]
                            if (c != '\\') { out.write(c.code); i++ }
                            else if (i + 1 < s.length && s[i + 1] == '\\') { out.write('\\'.code); i += 2 }
                            else if (i + 3 < s.length + 0 && s.substring(i + 1, minOf(i + 4, s.length)).let { o -> o.length == 3 && o.all { it in '0'..'7' } }) { out.write(s.substring(i + 1, i + 4).toInt(8)); i += 4 }
                            else throw PgException("22P02", "invalid input syntax for type bytea")
                        }
                        out.toByteArray() }
                    else -> throw PgException(SqlState.INVALID_PARAMETER_VALUE, "unrecognized encoding: \"${v[1]}\"")
                } } }
            "sha224", "sha256", "sha384", "sha512" -> { arity(1); BCall(Bytea, listOf(a.coerce(args[0], Bytea)), true, name) { v, _ -> MessageDigest.getInstance("SHA-" + name.removePrefix("sha")).digest(v[0] as ByteArray) } }
            "uuid_nil", "uuid_ns_dns", "uuid_ns_url", "uuid_ns_oid", "uuid_ns_x500", "uuid_generate_v1", "uuid_generate_v1mc", "uuid_generate_v4", "uuid_generate_v3", "uuid_generate_v5" -> {
                if (!installed("uuid-ossp")) return null
                when (name) {
                    "uuid_nil" -> { arity(0); BCall(Uuid, emptyList(), false, name) { _, _ -> UUID(0, 0) } }
                    "uuid_ns_dns" -> { arity(0); BCall(Uuid, emptyList(), false, name) { _, _ -> UUID.fromString("6ba7b810-9dad-11d1-80b4-00c04fd430c8") } }
                    "uuid_ns_url" -> { arity(0); BCall(Uuid, emptyList(), false, name) { _, _ -> UUID.fromString("6ba7b811-9dad-11d1-80b4-00c04fd430c8") } }
                    "uuid_ns_oid" -> { arity(0); BCall(Uuid, emptyList(), false, name) { _, _ -> UUID.fromString("6ba7b812-9dad-11d1-80b4-00c04fd430c8") } }
                    "uuid_ns_x500" -> { arity(0); BCall(Uuid, emptyList(), false, name) { _, _ -> UUID.fromString("6ba7b814-9dad-11d1-80b4-00c04fd430c8") } }
                    "uuid_generate_v4" -> { arity(0); BCall(Uuid, emptyList(), false, name) { _, _ -> UUID.randomUUID() } }
                    "uuid_generate_v1", "uuid_generate_v1mc" -> { arity(0); BCall(Uuid, emptyList(), false, name) { _, _ ->          // a time-based layout with random node bits
                        val now = System.currentTimeMillis() * 10_000 + 0x01B21DD213814000L; val r = java.util.concurrent.ThreadLocalRandom.current()
                        UUID((now and 0xFFFFFFFFL shl 32) or ((now shr 32 and 0xFFFFL) shl 16) or (0x1000L or (now shr 48 and 0x0FFFL)), (0x8000L or (r.nextLong() and 0x3FFFL) shl 48) or (r.nextLong() and 0xFFFFFFFFFFFFL or 0x010000000000L)) } }
                    "uuid_generate_v3", "uuid_generate_v5" -> { arity(2); BCall(Uuid, listOf(a.coerce(args[0], Uuid), text(1)), true, name) { v, _ -> if (name.endsWith("3")) nameUuid(v[0] as UUID, v[1] as String, "MD5", 3) else nameUuid(v[0] as UUID, v[1] as String, "SHA-1", 5) } }
                    else -> null
                }
            }
            "gen_random_bytes" -> { if (!installed("pgcrypto")) return null; arity(1); BCall(Bytea, listOf(a.coerce(args[0], Int4)), true, name) { v, _ -> val n = v[0] as Int; if (n < 1 || n > 1024) throw PgException("22023", "Length not in range"); ByteArray(n).also { java.security.SecureRandom().nextBytes(it) } } }
            "digest" -> { if (!installed("pgcrypto")) return null; arity(2); val first = if (args[0].type === Bytea) args[0] else text(0)
                BCall(Bytea, listOf(first, text(1)), true, name) { v, _ ->
                    val data = if (v[0] is ByteArray) v[0] as ByteArray else (v[0] as String).toByteArray(Charsets.UTF_8)
                    val alg = when ((v[1] as String).lowercase()) { "md5" -> "MD5"; "sha1" -> "SHA-1"; "sha224" -> "SHA-224"; "sha256" -> "SHA-256"; "sha384" -> "SHA-384"; "sha512" -> "SHA-512"; else -> throw PgException("22023", "Cannot use \"${v[1]}\": No such hash algorithm") }
                    MessageDigest.getInstance(alg).digest(data) } }
            else -> null
        }
    }
}
