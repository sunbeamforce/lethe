// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import java.nio.charset.Charset
import java.security.MessageDigest

/** `bytea` functions and the byte-string overloads of the string functions, plus small string helpers (`bit_length`, `convert_*`). */
internal object BinaryFunctions {
    private val hex = "0123456789abcdef"

    private fun noFn(name: String, args: List<Bound>): Nothing =
        throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")

    private fun charset(name: String, what: String): Charset {
        val n = name.lowercase().replace("-", "").replace("_", "")
        return when (n) {
            "utf8", "unicode" -> Charsets.UTF_8
            "latin1", "iso88591" -> Charsets.ISO_8859_1
            "sqlascii", "ascii" -> Charsets.US_ASCII
            "win1252", "windows1252" -> Charset.forName("windows-1252")
            "latin9", "iso885915" -> Charset.forName("ISO-8859-15")
            "latin2", "iso88592" -> Charset.forName("ISO-8859-2")
            else -> throw PgException("22023", "invalid $what encoding name \"$name\"")
        }
    }

    private fun indexOf(h: ByteArray, n: ByteArray): Int {
        if (n.isEmpty()) return 0
        outer@ for (i in 0..h.size - n.size) { for (j in n.indices) if (h[i + j] != n[j]) continue@outer; return i }
        return -1
    }

    /** `substring(bytes from f [for n])` with the text rules: positions before 1 are clipped, a negative length is an error. */
    private fun slice(b: ByteArray, from: Int, len: Int?): ByteArray {
        if (len != null && len < 0) throw PgException("22011", "negative substring length not allowed")
        val start = maxOf(from, 1) - 1
        val end = if (len == null) b.size else minOf(b.size.toLong(), from.toLong() - 1 + len).toInt()
        return if (start >= end || start >= b.size) ByteArray(0) else b.copyOfRange(start, end)
    }

    fun call(a: Analyzer, name: String, args: List<Bound>): Bound? {
        fun bytea(i: Int) = a.coerce(args[i], Bytea)
        fun int(i: Int) = a.coerce(args[i], Int4)
        fun text(i: Int) = a.coerce(args[i], Text)
        fun arity(vararg n: Int) { if (args.size !in n) noFn(name, args) }
        val first = args.firstOrNull()?.type
        val byteFirst = first === Bytea
        return when (name) {
            "bit_length" -> { arity(1); if (byteFirst) BCall(Int4, listOf(bytea(0)), true, name) { v, _ -> (v[0] as ByteArray).size * 8 } else BCall(Int4, listOf(text(0)), true, name) { v, _ -> (v[0] as String).toByteArray(Charsets.UTF_8).size * 8 } }
            "octet_length", "length" -> if (byteFirst && args.size == 1) BCall(Int4, listOf(bytea(0)), true, name) { v, _ -> (v[0] as ByteArray).size } else null
            "md5" -> if (byteFirst) { arity(1); BCall(Text, listOf(bytea(0)), true, name) { v, _ -> MessageDigest.getInstance("MD5").digest(v[0] as ByteArray).joinToString("") { "%02x".format(it) } } } else null
            "substr", "substring" -> if (byteFirst) { arity(2, 3); BCall(Bytea, listOf(bytea(0), int(1)) + (if (args.size == 3) listOf(int(2)) else emptyList()), true, name) { v, _ -> slice(v[0] as ByteArray, v[1] as Int, v.getOrNull(2) as Int?) } } else null
            "position", "strpos" -> if (byteFirst) { arity(2); BCall(Int4, listOf(bytea(0), bytea(1)), true, name) { v, _ -> indexOf(v[0] as ByteArray, v[1] as ByteArray) + 1 } } else null
            "overlay" -> if (byteFirst) {
                arity(3, 4)
                BCall(Bytea, listOf(bytea(0), bytea(1), int(2)) + (if (args.size == 4) listOf(int(3)) else emptyList()), true, name) { v, _ ->
                    val s = v[0] as ByteArray; val r = v[1] as ByteArray; val from = v[2] as Int; val len = if (v.size > 3) v[3] as Int else r.size
                    if (len < 0) throw PgException("22011", "negative substring length not allowed")
                    val head = s.copyOfRange(0, minOf(maxOf(from - 1, 0), s.size)); val tailStart = minOf(maxOf(from - 1 + len, 0).toLong(), s.size.toLong()).toInt()
                    head + r + s.copyOfRange(tailStart, s.size)
                }
            } else null
            "btrim", "ltrim", "rtrim" -> if (byteFirst) {
                arity(2)
                BCall(Bytea, listOf(bytea(0), bytea(1)), true, name) { v, _ ->
                    val s = v[0] as ByteArray; val set = (v[1] as ByteArray).toSet()
                    var lo = 0; var hi = s.size
                    if (name != "rtrim") while (lo < hi && s[lo] in set) lo++
                    if (name != "ltrim") while (hi > lo && s[hi - 1] in set) hi--
                    s.copyOfRange(lo, hi)
                }
            } else null
            "get_byte" -> { arity(2); BCall(Int4, listOf(bytea(0), int(1)), true, name) { v, _ ->
                val b = v[0] as ByteArray; val i = v[1] as Int
                if (i < 0 || i >= b.size) throw PgException("2202E", "index $i out of valid range, 0..${b.size - 1}")
                b[i].toInt() and 0xff } }
            "set_byte" -> { arity(3); BCall(Bytea, listOf(bytea(0), int(1), int(2)), true, name) { v, _ ->
                val b = (v[0] as ByteArray).copyOf(); val i = v[1] as Int
                if (i < 0 || i >= b.size) throw PgException("2202E", "index $i out of valid range, 0..${b.size - 1}")
                b[i] = (v[2] as Int).toByte(); b } }
            "get_bit" -> if (byteFirst) { arity(2); BCall(Int4, listOf(bytea(0), int(1)), true, name) { v, _ ->
                val b = v[0] as ByteArray; val i = v[1] as Int
                if (i < 0 || i >= b.size * 8) throw PgException("2202E", "index $i out of valid range, 0..${b.size * 8 - 1}")
                (b[i / 8].toInt() shr (i % 8)) and 1 } } else null
            "set_bit" -> if (byteFirst) { arity(3); BCall(Bytea, listOf(bytea(0), int(1), int(2)), true, name) { v, _ ->
                val b = (v[0] as ByteArray).copyOf(); val i = v[1] as Int; val bit = v[2] as Int
                if (i < 0 || i >= b.size * 8) throw PgException("2202E", "index $i out of valid range, 0..${b.size * 8 - 1}")
                if (bit != 0 && bit != 1) throw PgException("22023", "new bit must be 0 or 1")
                val mask = 1 shl (i % 8)
                b[i / 8] = (if (bit == 1) b[i / 8].toInt() or mask else b[i / 8].toInt() and mask.inv()).toByte(); b } } else null
            "convert_to" -> { arity(2); BCall(Bytea, listOf(text(0), text(1)), true, name) { v, _ -> (v[0] as String).toByteArray(charset(v[1] as String, "destination")) } }
            "convert_from" -> { arity(2); BCall(Text, listOf(bytea(0), text(1)), true, name) { v, _ ->
                val cs = charset(v[1] as String, "source")
                val decoder = cs.newDecoder()
                try { decoder.decode(java.nio.ByteBuffer.wrap(v[0] as ByteArray)).toString() }
                catch (e: java.nio.charset.CharacterCodingException) { throw PgException("22021", "invalid byte sequence for encoding \"${(v[1] as String).uppercase()}\"") } } }
            "convert" -> { arity(3); BCall(Bytea, listOf(bytea(0), text(1), text(2)), true, name) { v, _ ->
                val s = String(v[0] as ByteArray, charset(v[1] as String, "source")); s.toByteArray(charset(v[2] as String, "destination")) } }
            else -> null
        }
    }
}
