// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import java.math.BigDecimal

/** Arithmetic and accessors of `time with time zone`. */
internal object TimeTzFunctions {
    private const val DAY = Temporal.USECS_PER_DAY

    fun binary(a: Analyzer, op: String, l0: Bound, r0: Bound): Bound? {
        if (l0.type !== TimeTz && r0.type !== TimeTz) return null
        fun no(): Nothing = throw PgException(SqlState.UNDEFINED_FUNCTION, "operator does not exist: ${TypeSupport.display(l0.type)} $op ${TypeSupport.display(r0.type)}")
        if (op != "+" && op != "-") return null
        val tl = l0.type === TimeTz
        val other = if (tl) r0 else l0
        val t = if (tl) l0 else r0
        if (other.type === Interval || other.type === UnknownType && false) {
            if (!tl && op == "-") no()
            return BCall(TimeTz, listOf(t, other), true, op) { v, _ ->
                val x = v[0] as PgTimeTz; val iv = v[1] as PgInterval
                PgTimeTz(Math.floorMod(x.micros + (if (op == "+") iv.micros else -iv.micros), DAY), x.offset)
            }
        }
        if (other.type === Date && op == "+") {
            return BCall(Timestamptz, listOf(t, other), true, op) { v, _ ->
                val x = v[0] as PgTimeTz; val d = v[1] as PgDate
                PgTimestamp(d.days * DAY + x.micros - x.offset * 1_000_000L)
            }
        }
        no()
    }

    fun call(a: Analyzer, name: String, args: List<Bound>): Bound? {
        when (name) {
            "current_time" -> if (args.size <= 1) return BCall(TimeTz, emptyList(), false, name) { _, c ->
                val z = c.env.session.timeZone
                val utc = c.env.now().micros
                val local = Timestamptz.toLocal(utc, z)
                PgTimeTz(Math.floorMod(local, DAY), TimeTz.sessionOffset(c.env.session))
            }
            "extract", "date_part" -> if (args.size == 2 && args[1].type === TimeTz) {
                val isExtract = name == "extract"
                return BCall(if (isExtract) NumericType.UNCONSTRAINED else Float8, listOf(a.coerce(args[0], Text), args[1]), true, name) { v, _ ->
                    val x = v[1] as PgTimeTz; val field = (v[0] as String).lowercase()
                    fun n(l: Long) = PgNumeric.Finite(BigDecimal.valueOf(l).setScale(0))
                    val r: PgNumeric = when (field) {
                        "hour", "hours" -> n(x.micros / 3_600_000_000L)
                        "minute", "minutes", "min" -> n((x.micros / 60_000_000L) % 60)
                        "second", "seconds", "sec" -> PgNumeric.Finite(BigDecimal.valueOf(x.micros % 60_000_000L, 6))
                        "milliseconds", "millisecond", "msec" -> PgNumeric.Finite(BigDecimal.valueOf(x.micros % 60_000_000L, 3))
                        "microseconds", "microsecond", "usec" -> n(x.micros % 60_000_000L)
                        "timezone" -> n(x.offset.toLong())
                        "timezone_hour" -> n((x.offset / 3600).toLong())
                        "timezone_minute" -> n(((x.offset % 3600) / 60).toLong())
                        "epoch" -> PgNumeric.Finite(BigDecimal.valueOf(x.micros - x.offset * 1_000_000L, 6))
                        else -> throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "unit \"${v[0]}\" not supported for type time with time zone")
                    }
                    if (isExtract) r else (r as PgNumeric.Finite).value.toDouble()
                }
            }
            "timezone" -> if (args.size == 2 && args[1].type === TimeTz) {
                return BCall(TimeTz, listOf(a.coerce(args[0], Text), args[1]), true, name) { v, _ ->
                    val x = v[1] as PgTimeTz
                    val off = DateTimeOps.zone(v[0] as String).rules.getOffset(java.time.Instant.now()).totalSeconds
                    PgTimeTz(Math.floorMod(x.micros - x.offset * 1_000_000L + off * 1_000_000L, DAY), off)
                }
            }
        }
        return null
    }
}
