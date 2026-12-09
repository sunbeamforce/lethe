// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * A range value: two bounds of the subtype, each inclusive or exclusive or missing (infinite), or the empty range.
 * A missing bound has a null value and is never inclusive.
 */
internal class PgRange(val lower: Any?, val upper: Any?, val lowerInc: Boolean, val upperInc: Boolean, val lowerInf: Boolean, val upperInf: Boolean, val empty: Boolean) : Comparable<PgRange> {
    public companion object {
        public val EMPTY = PgRange(null, null, false, false, false, false, true)
    }

    /** `range_cmp`: empty sorts first, then by the lower bound, then by the upper bound. */
    override fun compareTo(other: PgRange): Int {
        if (empty || other.empty) return if (empty && other.empty) 0 else if (empty) -1 else 1
        val c = compareLowers(this, other)
        return if (c != 0) c else compareUppers(this, other)
    }

    override fun equals(other: Any?) = other is PgRange && compareTo(other) == 0
    override fun hashCode(): Int = if (empty) 1 else listOf(lowerInf, upperInf, lowerInc, upperInc, lower?.let { TypeSupport.key(it) }, upper?.let { TypeSupport.key(it) }).hashCode()

    internal fun lowerBound() = Bound(lower, lowerInc, lowerInf, true)
    internal fun upperBound() = Bound(upper, upperInc, upperInf, false)

    /** One end of a range, for comparing ends of different ranges. */
    internal class Bound(val value: Any?, val inclusive: Boolean, val infinite: Boolean, val isLower: Boolean)

    internal object Cmp {
        /** The order of two bounds on the number line: an infinite lower bound is first, an infinite upper bound last; at the same value `[x` comes before `(x` and `x)` before `x]`. */
        fun bounds(a: Bound, b: Bound): Int {
            if (a.infinite || b.infinite) {
                if (a.infinite && b.infinite) return if (a.isLower == b.isLower) 0 else if (a.isLower) -1 else 1
                return if (a.infinite) (if (a.isLower) -1 else 1) else (if (b.isLower) 1 else -1)
            }
            val c = TypeSupport.compare(a.value!!, b.value!!)
            if (c != 0) return c
            if (a.inclusive == b.inclusive) return 0
            // same value: for a lower bound, inclusive is earlier; for an upper bound, inclusive is later
            val aEarly = if (a.isLower) a.inclusive else !a.inclusive
            val bEarly = if (b.isLower) b.inclusive else !b.inclusive
            return if (aEarly == bEarly) 0 else if (aEarly) -1 else 1
        }
    }

    private fun compareLowers(a: PgRange, b: PgRange) = Cmp.bounds(a.lowerBound(), b.lowerBound())
    private fun compareUppers(a: PgRange, b: PgRange) = Cmp.bounds(a.upperBound(), b.upperBound())
}

/** `int4range`, `numrange`, ...: [subtype] is the element type; discrete subtypes (integers, dates) are kept in the canonical `[)` form. */
internal class RangeType(oid: Int, name: String, val arrayOid: Int, val subtype: PgType, discreteOverride: Boolean? = null) : PgType(oid, name, -1) {
    private val discrete = discreteOverride ?: (subtype === Int4 || subtype === Int8 || subtype === Date)
    /** The multirange type that goes with this range type. */
    public lateinit var multirange: MultiRangeType
    /** For a type made with `CREATE TYPE ... AS RANGE`: the schema and the creating transaction, as for composite types. */
    public var schema: String = "pg_catalog"
    public @Volatile var createdBy = 0L

    private fun isInfiniteDate(v: Any?) = subtype === Date && (v == PgDate.INFINITY || v == PgDate.NEG_INFINITY)

    private fun next(v: Any): Any = when (subtype) {
        Int4 -> { val x = v as Int; if (x == Int.MAX_VALUE) throw PgException.outOfRange("integer"); x + 1 }
        Int8 -> { val x = v as Long; if (x == Long.MAX_VALUE) throw PgException.outOfRange("bigint"); x + 1 }
        else -> { val d = v as PgDate; if (d.days >= Int.MAX_VALUE - 1) throw PgException(SqlState.DATETIME_FIELD_OVERFLOW, "date out of range"); PgDate(d.days + 1) }
    }

    /** Builds a range the way `make_range` does: bounds are checked, an empty interval becomes `empty`, and discrete types are canonicalized. */
    public fun make(lower: Any?, upper: Any?, lowerInc: Boolean, upperInc: Boolean): PgRange {
        val li = lower == null; val ui = upper == null
        var r = serialize(lower, upper, lowerInc && !li, upperInc && !ui)
        if (discrete && !r.empty) {
            var lo = r.lower; var up = r.upper; var linc = r.lowerInc; var uinc = r.upperInc
            if (!r.lowerInf && !linc && !isInfiniteDate(lo)) { lo = next(lo!!); linc = true }
            if (!r.upperInf && uinc && !isInfiniteDate(up)) { up = next(up!!); uinc = false }
            r = serialize(lo, up, linc, uinc, r.lowerInf, r.upperInf)
        }
        return r
    }

    private fun serialize(lower: Any?, upper: Any?, lowerInc: Boolean, upperInc: Boolean, lowerInf: Boolean = lower == null, upperInf: Boolean = upper == null): PgRange {
        if (!lowerInf && !upperInf) {
            val c = TypeSupport.compare(lower!!, upper!!)
            if (c > 0) throw PgException("22000", "range lower bound must be less than or equal to range upper bound")
            if (c == 0 && !(lowerInc && upperInc)) return PgRange.EMPTY
        }
        return PgRange(lower, upper, lowerInc && !lowerInf, upperInc && !upperInf, lowerInf, upperInf, false)
    }

    // ---- text ----

    private fun malformed(input: String, detail: String) = PgException(SqlState.INVALID_TEXT_REPRESENTATION, "malformed range literal: \"$input\"").withDetail(detail)

    override fun parse(input: String, session: Session): Any {
        val s = input.trim()
        if (s.equals("empty", ignoreCase = true)) return PgRange.EMPTY
        if (s.isEmpty() || (s[0] != '[' && s[0] != '(')) throw malformed(input, "Missing left parenthesis or bracket.")
        val lowerInc = s[0] == '['
        var i = 1
        fun bound(terminators: String): String? {
            // a bound: empty (infinite), or text with optional quotes and backslash escapes, up to a terminator
            val sb = StringBuilder(); var quoted = false; var any = false
            while (i < s.length) {
                val c = s[i]
                if (quoted) {
                    if (c == '"') { if (i + 1 < s.length && s[i + 1] == '"') { sb.append('"'); i += 2; continue }; quoted = false; i++; continue }
                    if (c == '\\' && i + 1 < s.length) { sb.append(s[i + 1]); i += 2; continue }
                    sb.append(c); i++; continue
                }
                if (c == '"') { quoted = true; any = true; i++; continue }
                if (c == '\\' && i + 1 < s.length) { sb.append(s[i + 1]); any = true; i += 2; continue }
                if (terminators.indexOf(c) >= 0) break
                sb.append(c); any = true; i++
            }
            if (quoted) throw malformed(input, "Unexpected end of input.")
            return if (!any) null else sb.toString()
        }
        val lowerText = bound(",")
        if (i >= s.length || s[i] != ',') throw malformed(input, "Missing comma after lower bound.")
        i++
        val upperText = bound(",)]")
        if (i >= s.length) throw malformed(input, "Unexpected end of input.")
        if (s[i] == ',') throw malformed(input, "Too many commas.")
        val upperInc = s[i] == ']'
        i++
        if (s.substring(i).isNotBlank()) throw malformed(input, "Junk after right parenthesis or bracket.")
        val lo = lowerText?.let { subtype.parse(it.let { t -> t }, session) }; val up = upperText?.let { subtype.parse(it, session) }
        return make(lo, up, lowerInc, upperInc)
    }

    private fun boundText(v: Any, session: Session): String {
        val t = subtype.format(v, session)
        val needsQuote = t.isEmpty() || t.any { it == '"' || it == '\\' || it == '(' || it == ')' || it == '[' || it == ']' || it == ',' || it.isWhitespace() }
        return if (needsQuote) "\"" + t.replace("\\", "\\\\").replace("\"", "\"\"") + "\"" else t
    }

    override fun format(value: Any, session: Session): String {
        val r = value as PgRange
        if (r.empty) return "empty"
        return (if (r.lowerInc) "[" else "(") + (if (r.lowerInf) "" else boundText(r.lower!!, session)) + "," + (if (r.upperInf) "" else boundText(r.upper!!, session)) + (if (r.upperInc) "]" else ")")
    }

    // ---- binary: a flags byte, then each finite bound as a length and the subtype's binary form ----

    override fun encode(value: Any): ByteArray {
        val r = value as PgRange
        val out = ByteArrayOutputStream(); val d = java.io.DataOutputStream(out)
        var flags = 0
        if (r.empty) flags = flags or 0x01
        if (r.lowerInc) flags = flags or 0x02
        if (r.upperInc) flags = flags or 0x04
        if (r.lowerInf) flags = flags or 0x08
        if (r.upperInf) flags = flags or 0x10
        d.writeByte(flags)
        if (!r.empty) {
            if (!r.lowerInf) { val b = subtype.encode(r.lower!!); d.writeInt(b.size); d.write(b) }
            if (!r.upperInf) { val b = subtype.encode(r.upper!!); d.writeInt(b.size); d.write(b) }
        }
        return out.toByteArray()
    }

    override fun decode(bytes: ByteArray): Any {
        val b = ByteBuffer.wrap(bytes); val flags = b.get().toInt() and 0xff
        if (flags and 0x01 != 0) return PgRange.EMPTY
        val lowerInf = flags and 0x08 != 0; val upperInf = flags and 0x10 != 0
        fun read(): Any { val n = b.int; val x = ByteArray(n); b.get(x); return subtype.decode(x) }
        val lo = if (lowerInf) null else read(); val up = if (upperInf) null else read()
        return make(lo, up, flags and 0x02 != 0, flags and 0x04 != 0)
    }
}

internal object RangeTypes {
    public val Int4Range = RangeType(3904, "int4range", 3905, Int4)
    public val NumRange = RangeType(3906, "numrange", 3907, NumericType.UNCONSTRAINED)
    public val TsRange = RangeType(3908, "tsrange", 3909, Timestamp)
    public val TstzRange = RangeType(3910, "tstzrange", 3911, Timestamptz)
    public val DateRange = RangeType(3912, "daterange", 3913, Date)
    public val Int8Range = RangeType(3926, "int8range", 3927, Int8)
    public val all: List<RangeType> = listOf(Int4Range, NumRange, TsRange, TstzRange, DateRange, Int8Range)
    public val multiranges: List<MultiRangeType> = listOf(
        MultiRangeType(4451, "int4multirange", 6150, Int4Range), MultiRangeType(4532, "nummultirange", 6151, NumRange), MultiRangeType(4533, "tsmultirange", 6152, TsRange),
        MultiRangeType(4534, "tstzmultirange", 6153, TstzRange), MultiRangeType(4535, "datemultirange", 6155, DateRange), MultiRangeType(4536, "int8multirange", 6157, Int8Range))
    public fun multirangeByName(name: String): MultiRangeType? = multiranges.firstOrNull { it.name == name }
    public fun byName(name: String): RangeType? = all.firstOrNull { it.name == name }
}
