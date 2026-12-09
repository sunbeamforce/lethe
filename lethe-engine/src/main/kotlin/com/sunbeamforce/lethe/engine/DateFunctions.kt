// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import java.time.LocalDate

/** Constructors and helpers for dates, times and intervals: `make_*`, `justify_*`, `isfinite`, `date_bin`, `timeofday`. */
internal object DateFunctions {
    private const val DAY = Temporal.USECS_PER_DAY

    private fun noFn(name: String, args: List<Bound>): Nothing =
        throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")

    private fun dateOutOfRange(y: Int, m: Int, d: Int): Nothing = throw PgException("22008", "date field value out of range: $y-${"%02d".format(m)}-${"%02d".format(d)}")

    /** Days since 2000-01-01 of a calendar date given as PostgreSQL does: a negative year counts BC, year 0 does not exist. */
    private fun days(y: Int, m: Int, d: Int): Long {
        if (y == 0) dateOutOfRange(y, m, d)
        val iso = if (y < 0) y + 1 else y
        val date = try { LocalDate.of(iso, m, d) } catch (e: java.time.DateTimeException) { dateOutOfRange(y, m, d) }
        return date.toEpochDay() - Temporal.EPOCH_DAYS
    }

    private fun timeMicros(h: Int, mi: Int, s: Double): Long {
        if (h !in 0..23 || mi !in 0..59 || s.isNaN() || s < 0 || s >= 60.0) {
            if (!(h == 24 && mi == 0 && s == 0.0)) throw PgException("22008", "time field value out of range: $h:${"%02d".format(mi)}:${java.math.BigDecimal(s).setScale(6, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString().let { if (s < 10) "0$it" else it }}")
        }
        return h * 3_600_000_000L + mi * 60_000_000L + Math.round(s * 1_000_000.0)
    }

    private fun sign(a: Long) = if (a < 0) -1 else if (a > 0) 1 else 0

    /** `justify_hours`: whole days out of the time part, then days and time get the same sign. */
    private fun justifyHours(iv: PgInterval): PgInterval {
        var d = iv.days.toLong() + iv.micros / DAY; var t = iv.micros % DAY
        if (d > 0 && t < 0) { t += DAY; d-- } else if (d < 0 && t > 0) { t -= DAY; d++ }
        return PgInterval(iv.months, d.toInt(), t)
    }

    private fun justifyDays(iv: PgInterval): PgInterval {
        var m = iv.months.toLong() + iv.days / 30; var d = (iv.days % 30).toLong()
        if (m > 0 && d < 0) { d += 30; m-- } else if (m < 0 && d > 0) { d -= 30; m++ }
        return PgInterval(m.toInt(), d.toInt(), iv.micros)
    }

    fun justifyInterval(iv: PgInterval): PgInterval {
        var t = iv.micros % DAY; var d = iv.days.toLong() + iv.micros / DAY
        var m = iv.months.toLong() + d / 30; d %= 30
        if (m > 0 && (d < 0 || (d == 0L && t < 0))) { d += 30; m-- } else if (m < 0 && (d > 0 || (d == 0L && t > 0))) { d -= 30; m++ }
        if (d > 0 && t < 0) { t += DAY; d-- } else if (d < 0 && t > 0) { t -= DAY; d++ }
        return PgInterval(m.toInt(), d.toInt(), t)
    }

    /** A timestamp plus an interval: months, then days (calendar days in the zone for `timestamptz`), then the time part. */
    private fun addInterval(micros: Long, iv: PgInterval, zoned: Boolean, zone: java.time.ZoneId): Long {
        val local = if (zoned) Timestamptz.toLocal(micros, zone) else micros
        val ldt = DateTimeOps.localDateTime(local).plusMonths(iv.months.toLong()).plusDays(iv.days.toLong())
        val back = (ldt.toLocalDate().toEpochDay() - Temporal.EPOCH_DAYS) * DAY + ldt.toLocalTime().toNanoOfDay() / 1000 + iv.micros
        return if (zoned) Timestamptz.toUtc(back, zone, "timestamp") else back
    }

    fun call(a: Analyzer, name: String, args: List<Bound>): Bound? {
        fun int(i: Int) = a.coerce(args[i], Int4)
        fun dbl(i: Int) = a.coerce(args[i], Float8)
        fun arity(vararg n: Int) { if (args.size !in n) noFn(name, args) }
        return when (name) {
            "make_date" -> { arity(3); BCall(Date, (0..2).map(::int), true, name) { v, _ -> PgDate(days(v[0] as Int, v[1] as Int, v[2] as Int).toInt()) } }
            "make_time" -> { arity(3); BCall(Time, listOf(int(0), int(1), dbl(2)), true, name) { v, _ -> PgTime(timeMicros(v[0] as Int, v[1] as Int, v[2] as Double)) } }
            "make_timestamp" -> { arity(6); BCall(Timestamp, listOf(int(0), int(1), int(2), int(3), int(4), dbl(5)), true, name) { v, _ ->
                PgTimestamp(days(v[0] as Int, v[1] as Int, v[2] as Int) * DAY + timeMicros(v[3] as Int, v[4] as Int, v[5] as Double)) } }
            "make_timestamptz" -> { arity(6, 7); BCall(Timestamptz, listOf(int(0), int(1), int(2), int(3), int(4), dbl(5)) + (if (args.size == 7) listOf(a.coerce(args[6], Text)) else emptyList()), true, name) { v, c ->
                val local = days(v[0] as Int, v[1] as Int, v[2] as Int) * DAY + timeMicros(v[3] as Int, v[4] as Int, v[5] as Double)
                val zone = if (v.size == 7) DateTimeOps.zone(v[6] as String) else c.env.session.timeZone
                PgTimestamp(Timestamptz.toUtc(local, zone, "timestamp")) } }
            "make_interval" -> { arity(0, 1, 2, 3, 4, 5, 6, 7)
                val bound = args.indices.map { if (it == 6) dbl(it) else int(it) }
                BCall(Interval, bound, true, name) { v, _ ->
                    fun i(k: Int) = (v.getOrNull(k) as Int?) ?: 0
                    val secs = (v.getOrNull(6) as Double?) ?: 0.0
                    if (secs.isNaN() || secs.isInfinite()) throw PgException("22008", "interval out of range")
                    PgInterval(i(0) * 12 + i(1), i(2) * 7 + i(3), i(4) * 3_600_000_000L + i(5) * 60_000_000L + Math.round(secs * 1_000_000.0))
                } }
            "justify_hours", "justify_days", "justify_interval" -> { arity(1); BCall(Interval, listOf(a.coerce(args[0], Interval)), true, name) { v, _ ->
                val iv = v[0] as PgInterval
                when (name) { "justify_hours" -> justifyHours(iv); "justify_days" -> justifyDays(iv); else -> justifyInterval(iv) } } }
            "isfinite" -> { arity(1)
                val x = if (args[0].type === UnknownType) a.coerce(args[0], Timestamptz) else args[0]
                when (x.type) {
                    Date -> BCall(Bool, listOf(x), true, name) { v, _ -> v[0] != PgDate.INFINITY && v[0] != PgDate.NEG_INFINITY }
                    Timestamp, Timestamptz -> BCall(Bool, listOf(x), true, name) { v, _ -> v[0] != PgTimestamp.INFINITY && v[0] != PgTimestamp.NEG_INFINITY }
                    Interval -> BCall(Bool, listOf(x), true, name) { _, _ -> true }
                    else -> noFn(name, args)
                } }
            "date_bin" -> { arity(3)
                val tz = args[1].type === Timestamptz
                val t: PgType = if (tz) Timestamptz else Timestamp
                if (args[1].type !== Timestamp && args[1].type !== Timestamptz) noFn(name, args)
                BCall(t, listOf(a.coerce(args[0], Interval), a.coerce(args[1], t), a.coerce(args[2], t)), true, name) { v, _ ->
                    val stride = v[0] as PgInterval
                    if (stride.months != 0) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "timestamps cannot be binned into intervals containing months or years")
                    val s = stride.days * DAY + stride.micros
                    if (s <= 0) throw PgException("22008", "stride must be greater than zero")
                    val src = (v[1] as PgTimestamp).micros; val origin = (v[2] as PgTimestamp).micros
                    PgTimestamp(origin + Math.floorDiv(src - origin, s) * s)
                } }
            "overlaps" -> { arity(4)
                val point = args.map { it.type }.filter { it !== Interval && it !== UnknownType }
                val t: PgType = when {
                    point.any { it === Timestamptz } -> Timestamptz
                    point.any { it === Timestamp || it === Date } -> Timestamp
                    point.any { it === Time } -> Time
                    else -> noFn(name, args)
                }
                val bound = args.map { if (it.type === Interval) it else a.coerce(it, t) }
                BCall(Bool, bound, false, name) { v, c ->
                    fun start(x: Any?): Long? = when (x) { null -> null; is PgTimestamp -> x.micros; is PgTime -> x.micros; else -> null }
                    fun end(s: Long?, x: Any?): Long? = when {
                        x == null -> null
                        x is PgInterval && s != null -> if (t === Time) s + x.micros else addInterval(s, x, t === Timestamptz, c.env.session.timeZone)
                        else -> start(x)
                    }
                    val s1 = start(v[0]); val e1 = end(s1, v[1]); val s2 = start(v[2]); val e2 = end(s2, v[3])
                    if (s1 == null || e1 == null || s2 == null || e2 == null) return@BCall null
                    var a1 = minOf(s1, e1); var b1 = maxOf(s1, e1); var a2 = minOf(s2, e2); var b2 = maxOf(s2, e2)
                    if (a1 > a2) { val ta = a1; a1 = a2; a2 = ta; val tb = b1; b1 = b2; b2 = tb }
                    a1 == a2 || a2 < b1
                } }
            "timeofday" -> { arity(0); BCall(Text, emptyList(), false, name) { _, c ->
                val z = c.env.session.timeZone
                val utc = (c.env.clockTime() as PgTimestamp).micros
                val ldt = DateTimeOps.localDateTime(Timestamptz.toLocal(utc, z))
                val secs = (Timestamptz.toLocal(utc, z) - utc) / 1_000_000L
                val zoneText = if (secs == 0L && z.id in setOf("UTC", "Z", "GMT")) "UTC" else "%s%02d%s".format(if (secs < 0) "-" else "+", Math.abs(secs) / 3600, if (Math.abs(secs) % 3600 == 0L) "" else ":%02d".format(Math.abs(secs) % 3600 / 60))
                ldt.format(java.time.format.DateTimeFormatter.ofPattern("EEE MMM dd HH:mm:ss.SSSSSS yyyy", java.util.Locale.ENGLISH)) + " " + zoneText
            } }
            else -> null
        }
    }
}
