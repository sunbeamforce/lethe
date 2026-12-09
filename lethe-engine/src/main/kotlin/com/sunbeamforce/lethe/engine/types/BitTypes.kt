// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/** A bit string: [length] bits, the first in the high bit of the first byte, unused trailing bits zero. */
internal class PgBits(val length: Int, val bytes: ByteArray) : Comparable<PgBits> {
    public fun bit(i: Int): Int = (bytes[i / 8].toInt() shr (7 - i % 8)) and 1
    override fun equals(other: Any?) = other is PgBits && length == other.length && bytes.contentEquals(other.bytes)
    override fun hashCode() = bytes.contentHashCode() * 31 + length
    /** `bitcmp`: the bytes first (so `01` is below `1`), then the length. */
    override fun compareTo(other: PgBits): Int { val c = java.util.Arrays.compareUnsigned(bytes, other.bytes); return if (c != 0) c else length.compareTo(other.length) }
    override fun toString(): String { val n = length; val sb = StringBuilder(n); for (i in 0 until n) sb.append(bit(i)); return sb.toString() }

    public companion object {
        public fun of(length: Int, bit: (Int) -> Int): PgBits {
            val b = ByteArray((length + 7) / 8)
            for (i in 0 until length) if (bit(i) != 0) b[i / 8] = (b[i / 8].toInt() or (0x80 shr (i % 8))).toByte()
            return PgBits(length, b)
        }

        /** `bit_in`: a leading `b` or `x` selects binary or hexadecimal digits, otherwise the digits are binary. */
        public fun parseInput(s: String): PgBits = if (s.startsWith("x") || s.startsWith("X")) parseHex(s.substring(1)) else if (s.startsWith("b") || s.startsWith("B")) parseBinary(s.substring(1)) else parseBinary(s)

        public fun parseBinary(s: String): PgBits {
            for (c in s) if (c != '0' && c != '1') throw PgException(SqlState.INVALID_TEXT_REPRESENTATION, "\"$c\" is not a valid binary digit")
            return of(s.length) { s[it] - '0' }
        }

        public fun parseHex(s: String): PgBits {
            val bits = StringBuilder()
            for (c in s) { val d = Character.digit(c, 16); if (d < 0) throw PgException(SqlState.INVALID_TEXT_REPRESENTATION, "\"$c\" is not a valid hexadecimal digit"); for (k in 3 downTo 0) bits.append((d shr k) and 1) }
            return parseBinary(bits.toString())
        }

        /** A literal as written: `b101` or `x1F`. */
        public fun parseLiteral(text: String): PgBits = if (text.startsWith("x") || text.startsWith("X")) parseHex(text.substring(1)) else parseBinary(text.substring(1))

        /** The low [n] bits of [v], most significant first (what a cast from an integer gives). */
        public fun fromLong(v: Long, n: Int): PgBits = of(n) { i -> val shift = n - 1 - i; if (shift >= 64) (if (v < 0) 1 else 0) else ((v shr shift) and 1L).toInt() }
    }
}

internal object BitSupport {
    /** The cast rule of `bit(n)`: pad with zeros or cut to exactly [n]. */
    public fun resize(v: PgBits, n: Int): PgBits = if (v.length == n) v else PgBits.of(n) { if (it < v.length) v.bit(it) else 0 }

    /** The length rule of the target type: an assignment demands an exact length (`bit(n)`) or at most n (`varbit(n)`); a cast pads or cuts. */
    public fun fit(v: PgBits, to: PgType, assignment: Boolean): PgBits {
        when (to) {
            is BitType -> { val n = to.limit ?: return v; if (assignment && v.length != n) throw PgException("22026", "bit string length ${v.length} does not match type bit($n)"); return resize(v, n) }
            is VarbitType -> { val n = to.limit ?: return v; if (v.length <= n) return v; if (assignment) throw PgException("22001", "bit string too long for type bit varying($n)"); return resize(v, n) }
            else -> return v
        }
    }
}

/** `bit` and `bit(n)`; [limit] is null for a value of any length (a literal, an expression result). */
internal class BitType(val limit: Int?) : PgType(1560, "bit", -1) {
    override fun parse(input: String, session: Session): Any = PgBits.parseInput(input)
    override fun format(value: Any, session: Session): String = value.toString()
    override fun encode(value: Any): ByteArray = (value as PgBits).let { b -> ByteArrayOutputStream().also { o -> java.io.DataOutputStream(o).also { d -> d.writeInt(b.length); d.write(b.bytes) } }.toByteArray() }
    override fun decode(bytes: ByteArray): Any { val b = ByteBuffer.wrap(bytes); val n = b.int; val x = ByteArray((n + 7) / 8); b.get(x); return PgBits(n, x) }
    override fun equals(other: Any?) = other is BitType && limit == other.limit
    override fun hashCode() = limit.hashCode()
}

/** `bit varying` / `varbit` and `varbit(n)`. */
internal class VarbitType(val limit: Int?) : PgType(1562, "varbit", -1) {
    override fun parse(input: String, session: Session): Any = PgBits.parseInput(input)
    override fun format(value: Any, session: Session): String = value.toString()
    override fun encode(value: Any): ByteArray = (value as PgBits).let { b -> ByteArrayOutputStream().also { o -> java.io.DataOutputStream(o).also { d -> d.writeInt(b.length); d.write(b.bytes) } }.toByteArray() }
    override fun decode(bytes: ByteArray): Any { val b = ByteBuffer.wrap(bytes); val n = b.int; val x = ByteArray((n + 7) / 8); b.get(x); return PgBits(n, x) }
    override fun equals(other: Any?) = other is VarbitType && limit == other.limit
    override fun hashCode() = limit.hashCode() + 1
}

internal object BitTypes {
    public val Bit = BitType(null)
    public val Varbit = VarbitType(null)
}
