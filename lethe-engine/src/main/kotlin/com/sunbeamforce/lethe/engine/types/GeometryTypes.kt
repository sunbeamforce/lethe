// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

import java.nio.ByteBuffer

internal data class PgPoint(val x: Double, val y: Double)
internal data class PgLine(val a: Double, val b: Double, val c: Double)
internal data class PgLseg(val p1: PgPoint, val p2: PgPoint)
/** A box keeps its corners normalised: [high] is the upper right, [low] the lower left. */
internal data class PgBox(val high: PgPoint, val low: PgPoint)
internal data class PgPath(val points: List<PgPoint>, val closed: Boolean)
internal data class PgPolygon(val points: List<PgPoint>)
internal data class PgCircle(val center: PgPoint, val radius: Double)

/** Text and binary I/O shared by the geometric types. */
internal object GeoText {
    private fun num(d: Double) = FloatText.format(d, false)
    fun point(p: PgPoint) = "(" + num(p.x) + "," + num(p.y) + ")"
    fun points(l: List<PgPoint>) = l.joinToString(",") { point(it) }

    fun bad(type: String, input: String) = PgException(SqlState.INVALID_TEXT_REPRESENTATION, "invalid input syntax for type $type: \"$input\"")

    /** The numbers of [input] in order, after checking that its brackets are balanced; null when it is not a list of numbers. */
    fun numbers(input: String): List<Double>? {
        val s = input.trim()
        if (s.isEmpty()) return null
        val stack = ArrayList<Char>()
        for (ch in s) when (ch) {
            '(', '[', '{', '<' -> stack += ch
            ')' -> if (stack.removeLastOrNull() != '(') return null
            ']' -> if (stack.removeLastOrNull() != '[') return null
            '}' -> if (stack.removeLastOrNull() != '{') return null
            '>' -> if (stack.removeLastOrNull() != '<') return null
        }
        if (stack.isNotEmpty()) return null
        val parts = s.map { if (it in "()[]{}<>") ' ' else it }.joinToString("").split(',').map { it.trim() }
        if (parts.any { it.isEmpty() }) return null
        return parts.map { p -> try { FloatText.parse(p, "double precision", false) as Double } catch (e: PgException) { return null } }
    }
}

internal abstract class GeoType(oid: Int, name: String, len: Int) : PgType(oid, name, len) {
    protected fun nums(input: String, count: Int): List<Double> {
        val n = GeoText.numbers(input)
        if (n == null || (count > 0 && n.size != count) || (count == 0 && (n.size < 2 || n.size % 2 != 0))) throw GeoText.bad(name, input)
        return n
    }
    protected fun pts(n: List<Double>) = n.chunked(2).map { PgPoint(it[0], it[1]) }
    protected fun bytes(vararg d: Double): ByteArray = ByteBuffer.allocate(8 * d.size).also { b -> d.forEach { b.putDouble(it) } }.array()
}

internal object GPoint : GeoType(600, "point", 16) {
    override fun parse(input: String, session: Session): Any { val n = nums(input, 2); return PgPoint(n[0], n[1]) }
    override fun format(value: Any, session: Session) = GeoText.point(value as PgPoint)
    override fun encode(value: Any) = (value as PgPoint).let { bytes(it.x, it.y) }
    override fun decode(bytes: ByteArray): Any = ByteBuffer.wrap(bytes).let { PgPoint(it.double, it.double) }
}

internal object GLseg : GeoType(601, "lseg", 32) {
    override fun parse(input: String, session: Session): Any { val n = nums(input, 4); return PgLseg(PgPoint(n[0], n[1]), PgPoint(n[2], n[3])) }
    override fun format(value: Any, session: Session) = (value as PgLseg).let { "[" + GeoText.points(listOf(it.p1, it.p2)) + "]" }
    override fun encode(value: Any) = (value as PgLseg).let { bytes(it.p1.x, it.p1.y, it.p2.x, it.p2.y) }
    override fun decode(bytes: ByteArray): Any = ByteBuffer.wrap(bytes).let { PgLseg(PgPoint(it.double, it.double), PgPoint(it.double, it.double)) }
}

internal object GBox : GeoType(603, "box", 32) {
    public fun of(a: PgPoint, b: PgPoint) = PgBox(PgPoint(maxOf(a.x, b.x), maxOf(a.y, b.y)), PgPoint(minOf(a.x, b.x), minOf(a.y, b.y)))
    override fun parse(input: String, session: Session): Any { val n = nums(input, 4); return of(PgPoint(n[0], n[1]), PgPoint(n[2], n[3])) }
    override fun format(value: Any, session: Session) = (value as PgBox).let { GeoText.points(listOf(it.high, it.low)) }
    override fun encode(value: Any) = (value as PgBox).let { bytes(it.high.x, it.high.y, it.low.x, it.low.y) }
    override fun decode(bytes: ByteArray): Any = ByteBuffer.wrap(bytes).let { PgBox(PgPoint(it.double, it.double), PgPoint(it.double, it.double)) }
}

internal object GLine : GeoType(628, "line", 24) {
    public fun through(p: PgPoint, q: PgPoint): PgLine =
        if (p.x == q.x) PgLine(-1.0, 0.0, p.x) else if (p.y == q.y) PgLine(0.0, -1.0, p.y) else { val m = (q.y - p.y) / (q.x - p.x); PgLine(m, -1.0, p.y - m * p.x) }
    override fun parse(input: String, session: Session): Any {
        val s = input.trim()
        if (s.startsWith("{")) { val n = nums(s, 3); if (n[0] == 0.0 && n[1] == 0.0) throw PgException(SqlState.INVALID_TEXT_REPRESENTATION, "invalid line specification: A and B cannot both be zero"); return PgLine(n[0], n[1], n[2]) }
        val n = nums(s, 4)
        if (n[0] == n[2] && n[1] == n[3]) throw PgException(SqlState.INVALID_TEXT_REPRESENTATION, "invalid line specification: must be two distinct points")
        return through(PgPoint(n[0], n[1]), PgPoint(n[2], n[3]))
    }
    override fun format(value: Any, session: Session) = (value as PgLine).let { "{" + FloatText.format(it.a, false) + "," + FloatText.format(it.b, false) + "," + FloatText.format(it.c, false) + "}" }
    override fun encode(value: Any) = (value as PgLine).let { bytes(it.a, it.b, it.c) }
    override fun decode(bytes: ByteArray): Any = ByteBuffer.wrap(bytes).let { PgLine(it.double, it.double, it.double) }
}

internal object GCircle : GeoType(718, "circle", 24) {
    override fun parse(input: String, session: Session): Any {
        val n = nums(input, 3)
        if (n[2] < 0) throw PgException(SqlState.INVALID_TEXT_REPRESENTATION, "invalid input syntax for type circle: \"$input\"")
        return PgCircle(PgPoint(n[0], n[1]), n[2])
    }
    override fun format(value: Any, session: Session) = (value as PgCircle).let { "<" + GeoText.point(it.center) + "," + FloatText.format(it.radius, false) + ">" }
    override fun encode(value: Any) = (value as PgCircle).let { bytes(it.center.x, it.center.y, it.radius) }
    override fun decode(bytes: ByteArray): Any = ByteBuffer.wrap(bytes).let { PgCircle(PgPoint(it.double, it.double), it.double) }
}

internal object GPath : GeoType(602, "path", -1) {
    override fun parse(input: String, session: Session): Any {
        val n = nums(input, 0)
        return PgPath(pts(n), !input.trim().startsWith("["))
    }
    override fun format(value: Any, session: Session) = (value as PgPath).let { (if (it.closed) "(" else "[") + GeoText.points(it.points) + (if (it.closed) ")" else "]") }
    override fun encode(value: Any): ByteArray = (value as PgPath).let { p -> ByteBuffer.allocate(5 + 16 * p.points.size).put(if (p.closed) 1 else 0).putInt(p.points.size).also { b -> p.points.forEach { b.putDouble(it.x).putDouble(it.y) } }.array() }
    override fun decode(bytes: ByteArray): Any = ByteBuffer.wrap(bytes).let { b -> val closed = b.get().toInt() != 0; val n = b.int; PgPath(List(n) { PgPoint(b.double, b.double) }, closed) }
}

internal object GPolygon : GeoType(604, "polygon", -1) {
    override fun parse(input: String, session: Session): Any = PgPolygon(pts(nums(input, 0)))
    override fun format(value: Any, session: Session) = "(" + GeoText.points((value as PgPolygon).points) + ")"
    override fun encode(value: Any): ByteArray = (value as PgPolygon).let { p -> ByteBuffer.allocate(4 + 16 * p.points.size).putInt(p.points.size).also { b -> p.points.forEach { b.putDouble(it.x).putDouble(it.y) } }.array() }
    override fun decode(bytes: ByteArray): Any = ByteBuffer.wrap(bytes).let { b -> val n = b.int; PgPolygon(List(n) { PgPoint(b.double, b.double) }) }
}

internal object GeoTypes { val all: List<PgType> = listOf(GPoint, GLseg, GBox, GLine, GCircle, GPath, GPolygon) }
