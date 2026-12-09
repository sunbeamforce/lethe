// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/** A multirange: an ordered list of non-empty, non-overlapping, non-adjacent ranges. */
internal class PgMultiRange(val ranges: List<PgRange>) : Comparable<PgMultiRange> {
    public val isEmpty: Boolean get() = ranges.isEmpty()
    override fun equals(other: Any?) = other is PgMultiRange && ranges == other.ranges
    override fun hashCode() = ranges.hashCode()
    override fun compareTo(other: PgMultiRange): Int {
        for (i in 0 until minOf(ranges.size, other.ranges.size)) { val c = ranges[i].compareTo(other.ranges[i]); if (c != 0) return c }
        return ranges.size.compareTo(other.ranges.size)
    }
}

internal class MultiRangeType(oid: Int, name: String, val arrayOid: Int, val range: RangeType) : PgType(oid, name, -1) {
    init { range.multirange = this }
    public var schema: String = "pg_catalog"
    public @Volatile var createdBy = 0L

    /** Sorts the ranges, drops empty ones and merges those that overlap or touch. */
    public fun make(ranges: List<PgRange>): PgMultiRange {
        val sorted = ranges.filter { !it.empty }.sortedWith { a, b -> a.compareTo(b) }
        val out = ArrayList<PgRange>()
        for (r in sorted) {
            val last = out.lastOrNull()
            if (last != null && (overlapsOrTouches(last, r))) out[out.size - 1] = merge(last, r) else out += r
        }
        return PgMultiRange(out)
    }

    private fun overlapsOrTouches(a: PgRange, b: PgRange): Boolean {
        // a starts first: they join when b begins no later than just after a ends
        if (a.upperInf) return true
        if (b.lowerInf) return true
        val c = TypeSupport.compare(a.upper!!, b.lower!!)
        return c > 0 || (c == 0 && (a.upperInc || b.lowerInc))
    }

    private fun merge(a: PgRange, b: PgRange): PgRange {
        val up = if (PgRange.Cmp.bounds(a.upperBound(), b.upperBound()) >= 0) a else b
        return PgRange(a.lower, up.upper, a.lowerInc, up.upperInc, a.lowerInf, up.upperInf, false)
    }

    private fun malformed(input: String, detail: String) = PgException(SqlState.INVALID_TEXT_REPRESENTATION, "malformed multirange literal: \"$input\"").withDetail(detail)

    override fun parse(input: String, session: Session): Any {
        val s = input.trim()
        if (!s.startsWith("{")) throw malformed(input, "Missing left brace.")
        if (!s.endsWith("}")) throw malformed(input, "Unexpected end of input.")
        val body = s.substring(1, s.length - 1)
        val out = ArrayList<PgRange>()
        var i = 0
        fun skip() { while (i < body.length && body[i].isWhitespace()) i++ }
        skip()
        if (i >= body.length) return PgMultiRange(emptyList())
        while (true) {
            skip()
            if (i >= body.length) throw malformed(input, "Expected range start.")
            val start = i
            if (body.regionMatches(i, "empty", 0, 5, ignoreCase = true)) i += 5
            else {
                if (body[i] != '[' && body[i] != '(') throw malformed(input, "Expected range start.")
                var quoted = false
                i++
                while (i < body.length) {
                    val c = body[i]
                    if (quoted) { if (c == '"') { if (i + 1 < body.length && body[i + 1] == '"') i++ else quoted = false } else if (c == '\\') i++ }
                    else if (c == '"') quoted = true
                    else if (c == ']' || c == ')') break
                    i++
                }
                if (i >= body.length) throw malformed(input, "Unexpected end of input.")
                i++
            }
            out += range.parse(body.substring(start, i), session) as PgRange
            skip()
            if (i >= body.length) break
            if (body[i] != ',') throw malformed(input, "Expected comma or end of multirange.")
            i++
        }
        return make(out)
    }

    override fun format(value: Any, session: Session): String = (value as PgMultiRange).ranges.joinToString(",", "{", "}") { range.format(it, session) }

    override fun encode(value: Any): ByteArray {
        val m = value as PgMultiRange
        val out = ByteArrayOutputStream(); val d = java.io.DataOutputStream(out)
        d.writeInt(m.ranges.size)
        for (r in m.ranges) { val b = range.encode(r); d.writeInt(b.size); d.write(b) }
        return out.toByteArray()
    }

    override fun decode(bytes: ByteArray): Any {
        val b = ByteBuffer.wrap(bytes); val n = b.int
        return make(List(n) { val len = b.int; val x = ByteArray(len); b.get(x); range.decode(x) as PgRange })
    }
}
