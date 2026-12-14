// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt

/** Operators, functions and casts of the geometric types. Comparisons use the server's 1e-6 tolerance. */
internal object GeometryFunctions {
    private const val EPS = 1.0e-6
    private fun eq(a: Double, b: Double) = a == b || abs(a - b) <= EPS
    private fun lt(a: Double, b: Double) = a < b - EPS
    private fun le(a: Double, b: Double) = a <= b + EPS
    private fun same(a: PgPoint, b: PgPoint) = eq(a.x, b.x) && eq(a.y, b.y)

    private fun dist(a: PgPoint, b: PgPoint) = hypot(a.x - b.x, a.y - b.y)
    private fun width(b: PgBox) = b.high.x - b.low.x
    private fun height(b: PgBox) = b.high.y - b.low.y
    private fun center(b: PgBox) = PgPoint((b.high.x + b.low.x) / 2, (b.high.y + b.low.y) / 2)
    private fun area(b: PgBox) = width(b) * height(b)
    private fun area(c: PgCircle) = Math.PI * c.radius * c.radius
    private fun length(s: PgLseg) = dist(s.p1, s.p2)

    private fun segments(points: List<PgPoint>): List<PgLseg> = points.indices.map { PgLseg(points[it], points[(it + 1) % points.size]) }

    private fun pointSegment(p: PgPoint, s: PgLseg): Double {
        val dx = s.p2.x - s.p1.x; val dy = s.p2.y - s.p1.y
        val len2 = dx * dx + dy * dy
        if (len2 == 0.0) return dist(p, s.p1)
        val t = ((p.x - s.p1.x) * dx + (p.y - s.p1.y) * dy) / len2
        return dist(p, PgPoint(s.p1.x + t.coerceIn(0.0, 1.0) * dx, s.p1.y + t.coerceIn(0.0, 1.0) * dy))
    }

    private fun onSegment(p: PgPoint, s: PgLseg) = pointSegment(p, s) <= EPS

    /** Whether [p] lies inside or on the boundary of the polygon. */
    private fun inside(p: PgPoint, poly: List<PgPoint>): Boolean {
        if (segments(poly).any { onSegment(p, it) }) return true
        var c = false
        var j = poly.size - 1
        for (i in poly.indices) {
            val a = poly[i]; val b = poly[j]
            if ((a.y > p.y) != (b.y > p.y) && p.x < (b.x - a.x) * (p.y - a.y) / (b.y - a.y) + a.x) c = !c
            j = i
        }
        return c
    }

    private fun cross(o: PgPoint, a: PgPoint, b: PgPoint) = (a.x - o.x) * (b.y - o.y) - (a.y - o.y) * (b.x - o.x)
    private fun intersects(s: PgLseg, t: PgLseg): Boolean {
        val d1 = cross(t.p1, t.p2, s.p1); val d2 = cross(t.p1, t.p2, s.p2); val d3 = cross(s.p1, s.p2, t.p1); val d4 = cross(s.p1, s.p2, t.p2)
        if (((d1 > 0 && d2 < 0) || (d1 < 0 && d2 > 0)) && ((d3 > 0 && d4 < 0) || (d3 < 0 && d4 > 0))) return true
        return onSegment(s.p1, t) || onSegment(s.p2, t) || onSegment(t.p1, s) || onSegment(t.p2, s)
    }
    private fun intersection(s: PgLseg, t: PgLseg): PgPoint? {
        val d = (s.p2.x - s.p1.x) * (t.p2.y - t.p1.y) - (s.p2.y - s.p1.y) * (t.p2.x - t.p1.x)
        if (d == 0.0) return null
        val u = ((t.p1.x - s.p1.x) * (t.p2.y - t.p1.y) - (t.p1.y - s.p1.y) * (t.p2.x - t.p1.x)) / d
        val v = ((t.p1.x - s.p1.x) * (s.p2.y - s.p1.y) - (t.p1.y - s.p1.y) * (s.p2.x - s.p1.x)) / d
        return if (u in 0.0..1.0 && v in 0.0..1.0) PgPoint(s.p1.x + u * (s.p2.x - s.p1.x), s.p1.y + u * (s.p2.y - s.p1.y)) else null
    }

    private fun boxContainsPoint(b: PgBox, p: PgPoint) = le(p.x, b.high.x) && le(b.low.x, p.x) && le(p.y, b.high.y) && le(b.low.y, p.y)
    private fun boxContainsBox(a: PgBox, b: PgBox) = le(b.high.x, a.high.x) && le(a.low.x, b.low.x) && le(b.high.y, a.high.y) && le(a.low.y, b.low.y)
    private fun boxOverlap(a: PgBox, b: PgBox) = le(b.low.x, a.high.x) && le(a.low.x, b.high.x) && le(b.low.y, a.high.y) && le(a.low.y, b.high.y)
    private fun polyOverlap(a: PgPolygon, b: PgPolygon): Boolean =
        segments(a.points).any { s -> segments(b.points).any { intersects(s, it) } } || a.points.any { inside(it, b.points) } || b.points.any { inside(it, a.points) }

    private fun mul(a: PgPoint, b: PgPoint) = PgPoint(a.x * b.x - a.y * b.y, a.x * b.y + a.y * b.x)
    private fun div(a: PgPoint, b: PgPoint): PgPoint {
        val d = b.x * b.x + b.y * b.y
        if (d == 0.0) throw PgException(SqlState.DIVISION_BY_ZERO, "division by zero")
        return PgPoint((a.x * b.x + a.y * b.y) / d, (a.y * b.x - a.x * b.y) / d)
    }

    /** The polygon with [n] points on a circle: the first at the left (angle 0 is `(-r, 0)` from the centre), going clockwise as the server's does. */
    private fun circlePolygon(c: PgCircle, n: Int): PgPolygon {
        return PgPolygon((0 until n).map { i -> val angle = (2.0 * Math.PI * i) / n; PgPoint(c.center.x - c.radius * Math.cos(angle), c.center.y + c.radius * Math.sin(angle)) })
    }

    private fun boxPolygon(b: PgBox) = PgPolygon(listOf(PgPoint(b.low.x, b.low.y), PgPoint(b.low.x, b.high.y), PgPoint(b.high.x, b.high.y), PgPoint(b.high.x, b.low.y)))

    fun cast(from: PgType, to: PgType, v: Any): Any? = when {
        from === GBox && to === GLseg -> (v as PgBox).let { PgLseg(it.high, it.low) }
        from === GBox && to === GPoint -> center(v as PgBox)
        from === GCircle && to === GPoint -> (v as PgCircle).center
        from === GCircle && to === GPolygon -> circlePolygon(v as PgCircle, 12)
        from === GLseg && to === GPoint -> (v as PgLseg).let { PgPoint((it.p1.x + it.p2.x) / 2, (it.p1.y + it.p2.y) / 2) }
        from === GPolygon && to === GBox -> (v as PgPolygon).points.let { ps -> PgBox(PgPoint(ps.maxOf { it.x }, ps.maxOf { it.y }), PgPoint(ps.minOf { it.x }, ps.minOf { it.y })) }
        from === GPolygon && to === GCircle -> (v as PgPolygon).let { pg ->
            val c = PgPoint(pg.points.sumOf { it.x } / pg.points.size, pg.points.sumOf { it.y } / pg.points.size)
            PgCircle(c, pg.points.sumOf { dist(it, c) } / pg.points.size)
        }
        from === GPolygon && to === GPoint -> (v as PgPolygon).let { pg -> PgPoint(pg.points.sumOf { it.x } / pg.points.size, pg.points.sumOf { it.y } / pg.points.size) }
        from === GBox && to === GPolygon -> boxPolygon(v as PgBox)
        from === GBox && to === GCircle -> (v as PgBox).let { PgCircle(center(it), hypot(width(it) / 2, height(it) / 2)) }
        from === GCircle && to === GBox -> (v as PgCircle).let { val d = it.radius / sqrt(2.0); PgBox(PgPoint(it.center.x + d, it.center.y + d), PgPoint(it.center.x - d, it.center.y - d)) }
        from === GPoint && to === GBox -> GBox.of(v as PgPoint, v)
        from === GPolygon && to === GPath -> PgPath((v as PgPolygon).points, true)
        from === GPath && to === GPolygon -> (v as PgPath).let { if (!it.closed) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "open path cannot be converted to polygon"); PgPolygon(it.points) }
        else -> null
    }

    fun binary(a: Analyzer, op: String, l0: Bound, r0: Bound): Bound? {
        val lt = l0.type; val rt = r0.type
        if (lt !is GeoType && rt !is GeoType) return null
        fun no(): Nothing = throw PgException(SqlState.UNDEFINED_FUNCTION, "operator does not exist: ${TypeSupport.display(lt)} $op ${TypeSupport.display(rt)}")
        // an untyped literal takes the type of the other side
        val l = if (lt === UnknownType) a.coerce(l0, rt) else l0
        val r = if (rt === UnknownType) a.coerce(r0, lt) else r0
        val x = l.type; val y = r.type
        fun <T> make(type: PgType, f: (Any, Any) -> T?): Bound = BCall(type, listOf(l, r), true, op) { v, _ -> f(v[0]!!, v[1]!!) }
        fun bool(f: (Any, Any) -> Boolean): Bound = make(Bool) { p, q -> f(p, q) }
        fun flt(f: (Any, Any) -> Double): Bound = make(Float8) { p, q -> f(p, q) }
        when (op) {
            "+", "-", "*", "/" -> {
                if (x === GPoint && y === GPoint) return make(GPoint) { p, q -> p as PgPoint; q as PgPoint
                    when (op) { "+" -> PgPoint(p.x + q.x, p.y + q.y); "-" -> PgPoint(p.x - q.x, p.y - q.y); "*" -> mul(p, q); else -> div(p, q) } }
                if (x === GBox && y === GPoint) return make(GBox) { p, q -> p as PgBox; q as PgPoint
                    fun f(c: PgPoint) = when (op) { "+" -> PgPoint(c.x + q.x, c.y + q.y); "-" -> PgPoint(c.x - q.x, c.y - q.y); "*" -> mul(c, q); else -> div(c, q) }
                    GBox.of(f(p.high), f(p.low)) }
                if (x === GCircle && y === GPoint && (op == "+" || op == "-")) return make(GCircle) { p, q -> p as PgCircle; q as PgPoint
                    PgCircle(if (op == "+") PgPoint(p.center.x + q.x, p.center.y + q.y) else PgPoint(p.center.x - q.x, p.center.y - q.y), p.radius) }
                no()
            }
            "~=" -> return when {
                x === GPoint && y === GPoint -> bool { p, q -> same(p as PgPoint, q as PgPoint) }
                x === GBox && y === GBox -> bool { p, q -> p as PgBox; q as PgBox; same(p.high, q.high) && same(p.low, q.low) }
                x === GCircle && y === GCircle -> bool { p, q -> p as PgCircle; q as PgCircle; same(p.center, q.center) && eq(p.radius, q.radius) }
                x === GPolygon && y === GPolygon -> bool { p, q -> p as PgPolygon; q as PgPolygon
                    p.points.size == q.points.size && p.points.indices.any { s -> p.points.indices.all { i -> same(p.points[i], q.points[(i + s) % q.points.size]) } } }
                else -> no()
            }
            "=", "<>", "!=", "<", ">", "<=", ">=" -> {
                if (x !== y) no()
                val key: ((Any) -> Double)? = when (x) { GBox -> { b -> area(b as PgBox) }; GCircle -> { c -> area(c as PgCircle) }; GLseg -> { s -> length(s as PgLseg) }; else -> null }
                if (key == null) no()
                return bool { p, q -> val kp = key(p); val kq = key(q)
                    when (op) { "=" -> eq(kp, kq); "<>", "!=" -> !eq(kp, kq); "<" -> lt(kp, kq); ">" -> lt(kq, kp); "<=" -> le(kp, kq); else -> le(kq, kp) } }
            }
            "<->" -> return when {
                x === GPoint && y === GPoint -> flt { p, q -> dist(p as PgPoint, q as PgPoint) }
                x === GCircle && y === GCircle -> flt { p, q -> p as PgCircle; q as PgCircle; maxOf(0.0, dist(p.center, q.center) - p.radius - q.radius) }
                x === GCircle && y === GPoint -> flt { p, q -> p as PgCircle; maxOf(0.0, dist(p.center, q as PgPoint) - p.radius) }
                x === GPoint && y === GCircle -> flt { p, q -> q as PgCircle; maxOf(0.0, dist(p as PgPoint, q.center) - q.radius) }
                x === GPoint && y === GLseg -> flt { p, q -> pointSegment(p as PgPoint, q as PgLseg) }
                x === GLseg && y === GPoint -> flt { p, q -> pointSegment(q as PgPoint, p as PgLseg) }
                x === GPoint && y === GPolygon -> flt { p, q -> polyDistance(p as PgPoint, q as PgPolygon) }
                x === GPolygon && y === GPoint -> flt { p, q -> polyDistance(q as PgPoint, p as PgPolygon) }
                else -> no()
            }
            "@>" -> return when {
                x === GBox && y === GPoint -> bool { p, q -> boxContainsPoint(p as PgBox, q as PgPoint) }
                x === GBox && y === GBox -> bool { p, q -> boxContainsBox(p as PgBox, q as PgBox) }
                x === GCircle && y === GPoint -> bool { p, q -> p as PgCircle; le(dist(p.center, q as PgPoint), p.radius) }
                x === GCircle && y === GCircle -> bool { p, q -> p as PgCircle; q as PgCircle; le(dist(p.center, q.center) + q.radius, p.radius) }
                x === GPolygon && y === GPoint -> bool { p, q -> inside(q as PgPoint, (p as PgPolygon).points) }
                x === GPolygon && y === GPolygon -> bool { p, q -> (q as PgPolygon).points.all { inside(it, (p as PgPolygon).points) } }
                else -> no()
            }
            "<@" -> return when {
                x === GPoint && y === GBox -> bool { p, q -> boxContainsPoint(q as PgBox, p as PgPoint) }
                x === GBox && y === GBox -> bool { p, q -> boxContainsBox(q as PgBox, p as PgBox) }
                x === GPoint && y === GCircle -> bool { p, q -> q as PgCircle; le(dist(q.center, p as PgPoint), q.radius) }
                x === GCircle && y === GCircle -> bool { p, q -> p as PgCircle; q as PgCircle; le(dist(q.center, p.center) + p.radius, q.radius) }
                x === GPoint && y === GPolygon -> bool { p, q -> inside(p as PgPoint, (q as PgPolygon).points) }
                x === GPolygon && y === GPolygon -> bool { p, q -> (p as PgPolygon).points.all { inside(it, (q as PgPolygon).points) } }
                else -> no()
            }
            "&&" -> return when {
                x === GBox && y === GBox -> bool { p, q -> boxOverlap(p as PgBox, q as PgBox) }
                x === GCircle && y === GCircle -> bool { p, q -> p as PgCircle; q as PgCircle; le(dist(p.center, q.center), p.radius + q.radius) }
                x === GPolygon && y === GPolygon -> bool { p, q -> polyOverlap(p as PgPolygon, q as PgPolygon) }
                else -> no()
            }
            "<<", ">>", "&<", "&>", "<<|", "|>>", "&<|", "|&>" -> {
                if (x === GBox && y === GBox) return bool { p, q -> p as PgBox; q as PgBox
                    when (op) { "<<" -> lt(p.high.x, q.low.x); ">>" -> lt(q.high.x, p.low.x); "&<" -> le(p.high.x, q.high.x); "&>" -> le(q.low.x, p.low.x)
                        "<<|" -> lt(p.high.y, q.low.y); "|>>" -> lt(q.high.y, p.low.y); "&<|" -> le(p.high.y, q.high.y); else -> le(q.low.y, p.low.y) } }
                if (x === GPoint && y === GPoint && op in setOf("<<", ">>", "<<|", "|>>")) return bool { p, q -> p as PgPoint; q as PgPoint
                    when (op) { "<<" -> lt(p.x, q.x); ">>" -> lt(q.x, p.x); "<<|" -> lt(p.y, q.y); else -> lt(q.y, p.y) } }
                no()
            }
            "?-" -> if (x === GPoint && y === GPoint) return bool { p, q -> eq((p as PgPoint).y, (q as PgPoint).y) } else no()
            "?|" -> if (x === GPoint && y === GPoint) return bool { p, q -> eq((p as PgPoint).x, (q as PgPoint).x) } else no()
            "?-|" -> if (x === GLseg && y === GLseg) return bool { p, q -> slopeProduct(p as PgLseg, q as PgLseg) } else no()
            "?||" -> if (x === GLseg && y === GLseg) return bool { p, q -> parallel(p as PgLseg, q as PgLseg) } else no()
            "?#" -> if (x === GLseg && y === GLseg) return bool { p, q -> intersects(p as PgLseg, q as PgLseg) } else no()
            "#" -> {
                if (x === GBox && y === GBox) return make(GBox) { p, q -> p as PgBox; q as PgBox
                    val hi = PgPoint(minOf(p.high.x, q.high.x), minOf(p.high.y, q.high.y)); val lo = PgPoint(maxOf(p.low.x, q.low.x), maxOf(p.low.y, q.low.y))
                    if (hi.x < lo.x || hi.y < lo.y) null else PgBox(hi, lo) }
                if (x === GLseg && y === GLseg) return make(GPoint) { p, q -> intersection(p as PgLseg, q as PgLseg) }
                no()
            }
        }
        return null
    }

    private fun polyDistance(p: PgPoint, poly: PgPolygon): Double = if (inside(p, poly.points)) 0.0 else segments(poly.points).minOf { pointSegment(p, it) }
    private fun parallel(a: PgLseg, b: PgLseg) = eq((a.p2.x - a.p1.x) * (b.p2.y - b.p1.y), (a.p2.y - a.p1.y) * (b.p2.x - b.p1.x))
    private fun slopeProduct(a: PgLseg, b: PgLseg) = eq((a.p2.x - a.p1.x) * (b.p2.x - b.p1.x) + (a.p2.y - a.p1.y) * (b.p2.y - b.p1.y), 0.0)

    private fun pathLength(p: PgPath): Double {
        var t = 0.0
        for (i in 0 until p.points.size - 1) t += dist(p.points[i], p.points[i + 1])
        if (p.closed && p.points.size > 1) t += dist(p.points.last(), p.points.first())
        return t
    }
    private fun polygonArea(pts: List<PgPoint>): Double { var s = 0.0; for (i in pts.indices) { val a = pts[i]; val b = pts[(i + 1) % pts.size]; s += a.x * b.y - b.x * a.y }; return abs(s) / 2 }

    fun isSubscriptable(t: PgType) = t === GPoint || t === GBox || t === GLseg || t === GLine

    private fun elementCount(t: PgType) = when (t) { GPoint, GBox, GLseg -> 2; else -> 3 }
    private fun elementType(t: PgType): PgType = if (t === GBox || t === GLseg) GPoint else Float8
    private fun elementOf(v: Any, i: Int): Any? = when (v) {
        is PgPoint -> if (i == 0) v.x else if (i == 1) v.y else null
        is PgBox -> if (i == 0) v.high else if (i == 1) v.low else null
        is PgLseg -> if (i == 0) v.p1 else if (i == 1) v.p2 else null
        is PgLine -> if (i == 0) v.a else if (i == 1) v.b else if (i == 2) v.c else null
        else -> null
    }

    /** `p[0]` on a point, box, lseg or line: the server reads them as short arrays; an index outside the range gives NULL and a slice is refused. */
    fun subscript(a: Analyzer, arr: Bound, e: com.sunbeamforce.lethe.sql.Expr.Subscript, scope: Scope): Bound? {
        if (!isSubscriptable(arr.type)) return null
        if (e.subs.any { it.slice }) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "slices of fixed-length arrays not implemented")
        if (e.subs.size != 1) throw PgException(SqlState.DATATYPE_MISMATCH, "wrong number of array subscripts")
        val index = a.coerce(a.bind(e.subs[0].upper ?: e.subs[0].lower!!, scope), Int4)
        return BCall(elementType(arr.type), listOf(arr, index), false, "subscript") { v, _ -> if (v[0] == null || v[1] == null) null else elementOf(v[0]!!, v[1] as Int) }
    }

    /** `SET col[i] = value` on a point, box, lseg or line: the whole value with that element replaced. */
    fun assignElement(a: Analyzer, scope: Scope, current: Bound, index: com.sunbeamforce.lethe.sql.Expr, value: com.sunbeamforce.lethe.sql.Expr, what: String): Bound {
        val type = current.type
        val i = a.coerce(a.bind(index, scope), Int4)
        val v = a.coerce(a.bind(value, scope), elementType(type), assignment = true, what = "column \"$what\"")
        return BCall(type, listOf(current, i, v), false, "assign") { x, _ ->
            val cur = x[0]; val k = x[1] as Int?
            if (k == null || k !in 0 until elementCount(type)) throw PgException("2202E", "array subscript out of range")
            if (x[2] == null) return@BCall cur          // assigning NULL to a coordinate leaves the value as it is
            when (cur) {
                is PgPoint -> if (k == 0) PgPoint(x[2] as Double, cur.y) else PgPoint(cur.x, x[2] as Double)
                is PgBox -> if (k == 0) GBox.of(x[2] as PgPoint, cur.low) else GBox.of(cur.high, x[2] as PgPoint)
                is PgLseg -> if (k == 0) PgLseg(x[2] as PgPoint, cur.p2) else PgLseg(cur.p1, x[2] as PgPoint)
                is PgLine -> when (k) { 0 -> PgLine(x[2] as Double, cur.b, cur.c); 1 -> PgLine(cur.a, x[2] as Double, cur.c); else -> PgLine(cur.a, cur.b, x[2] as Double) }
                else -> cur
            }
        }
    }

    fun call(a: Analyzer, name: String, args: List<Bound>): Bound? {
        val t = args.map { it.type }
        fun bad(): Nothing = throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${t.joinToString(", ") { TypeSupport.display(it) }}) does not exist")
        fun one(type: PgType, f: (Any) -> Any?): Bound = BCall(type, listOf(args[0]), true, name) { v, _ -> f(v[0]!!) }
        fun two(type: PgType, f: (Any, Any) -> Any?): Bound = BCall(type, listOf(args[0], args[1]), true, name) { v, _ -> f(v[0]!!, v[1]!!) }
        val geo = t.any { it is GeoType }
        when (name) {
            "point" -> if (args.size == 2 && !geo) return BCall(GPoint, listOf(a.coerce(args[0], Float8), a.coerce(args[1], Float8)), true, name) { v, _ -> PgPoint(v[0] as Double, v[1] as Double) }
            "lseg" -> if (args.size == 2 && t[0] === GPoint && t[1] === GPoint) return two(GLseg) { p, q -> PgLseg(p as PgPoint, q as PgPoint) }
            "box" -> if (args.size == 2 && t[0] === GPoint && t[1] === GPoint) return two(GBox) { p, q -> GBox.of(p as PgPoint, q as PgPoint) }
            "line" -> if (args.size == 2 && t[0] === GPoint && t[1] === GPoint) return two(GLine) { p, q ->
                if (p == q) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "invalid line specification: must be two distinct points"); GLine.through(p as PgPoint, q as PgPoint) }
            "circle" -> if (args.size == 2 && t[0] === GPoint) return BCall(GCircle, listOf(args[0], a.coerce(args[1], Float8)), true, name) { v, _ ->
                val r = v[1] as Double; if (r < 0) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "cannot convert circle with negative radius"); PgCircle(v[0] as PgPoint, r) }
            "path" -> if (args.size == 1 && t[0] === GPolygon) return one(GPath) { PgPath((it as PgPolygon).points, true) }
            "polygon" -> if (args.size == 1 && t[0] === GPath) return one(GPolygon) { cast(GPath, GPolygon, it) }
                else if (args.size == 1 && t[0] === GBox) return one(GPolygon) { boxPolygon(it as PgBox) }
                else if (args.size == 1 && t[0] === GCircle) return one(GPolygon) { circlePolygon(it as PgCircle, 12) }
                else if (args.size == 2 && t[1] === GCircle) return BCall(GPolygon, listOf(a.coerce(args[0], Int4), args[1]), true, name) { v, _ ->
                    val n = v[0] as Int; if (n < 2) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "must request at least 2 points"); circlePolygon(v[1] as PgCircle, n) }
            "area" -> if (args.size == 1) when (t[0]) {
                GBox -> return one(Float8) { area(it as PgBox) }
                GCircle -> return one(Float8) { area(it as PgCircle) }
                GPath -> return one(Float8) { p -> p as PgPath; if (p.closed) polygonArea(p.points) else null }
                else -> {}
            }
            "center" -> if (args.size == 1) when (t[0]) { GBox -> return one(GPoint) { center(it as PgBox) }; GCircle -> return one(GPoint) { (it as PgCircle).center }; else -> {} }
            "diameter" -> if (args.size == 1 && t[0] === GCircle) return one(Float8) { (it as PgCircle).radius * 2 }
            "radius" -> if (args.size == 1 && t[0] === GCircle) return one(Float8) { (it as PgCircle).radius }
            "height" -> if (args.size == 1 && t[0] === GBox) return one(Float8) { height(it as PgBox) }
            "width" -> if (args.size == 1 && t[0] === GBox) return one(Float8) { width(it as PgBox) }
            "length" -> if (args.size == 1) when (t[0]) { GLseg -> return one(Float8) { length(it as PgLseg) }; GPath -> return one(Float8) { pathLength(it as PgPath) }; else -> {} }
            "npoints" -> if (args.size == 1) when (t[0]) { GPath -> return one(Int4) { (it as PgPath).points.size }; GPolygon -> return one(Int4) { (it as PgPolygon).points.size }; else -> {} }
            "isclosed" -> if (args.size == 1 && t[0] === GPath) return one(Bool) { (it as PgPath).closed }
            "isopen" -> if (args.size == 1 && t[0] === GPath) return one(Bool) { !(it as PgPath).closed }
            "popen" -> if (args.size == 1 && t[0] === GPath) return one(GPath) { PgPath((it as PgPath).points, false) }
            "pclose" -> if (args.size == 1 && t[0] === GPath) return one(GPath) { PgPath((it as PgPath).points, true) }
            "bound_box" -> if (args.size == 2 && t[0] === GBox && t[1] === GBox) return two(GBox) { p, q -> p as PgBox; q as PgBox
                PgBox(PgPoint(maxOf(p.high.x, q.high.x), maxOf(p.high.y, q.high.y)), PgPoint(minOf(p.low.x, q.low.x), minOf(p.low.y, q.low.y))) }
            "slope" -> if (args.size == 2 && t[0] === GPoint && t[1] === GPoint) return two(Float8) { p, q -> p as PgPoint; q as PgPoint; (q.y - p.y) / (q.x - p.x) }
        }
        return null
    }
}
