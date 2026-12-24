// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import java.math.BigDecimal

/** Set-returning functions usable in FROM. Arguments are evaluated once per scan. */
internal object TableFunctions {
    /** `generate_series(start, stop[, step])` over integers and numerics; returns the element type and a generator. */
    fun generateSeries(a: Analyzer, args: List<Bound>): Pair<PgType, (Array<Any?>, EvalContext) -> List<Any?>> {
        var common: PgType = UnknownType
        for (x in args.take(2)) common = TypeSupport.commonType(common, x.type) ?: throw PgException(SqlState.UNDEFINED_FUNCTION, "function generate_series(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")
        if (args.size == 3 && (TypeSupport.isTemporalPoint(common) || args[0].type === Date)) {
            val tt: PgType = if (common === Timestamp) Timestamp else Timestamptz
            val bound = listOf(a.coerce(args[0], tt), a.coerce(args[1], tt), a.coerce(args[2], Interval))
            return tt to { row, ctx ->
                val v = bound.map { it.eval(row, ctx) }
                if (v.any { it == null }) emptyList() else temporalSeries((v[0] as PgTimestamp).micros, (v[1] as PgTimestamp).micros, v[2] as PgInterval, tt === Timestamptz, ctx.env.session.timeZone)
            }
        }
        val t: PgType = when {
            common === UnknownType || common === Int2 || common === Int4 -> Int4
            common === Int8 -> Int8
            common is NumericType -> NumericType.UNCONSTRAINED
            else -> throw PgException(SqlState.UNDEFINED_FUNCTION, "function generate_series(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")
        }
        val bound = args.map { a.coerce(it, t) }
        return t to { row, ctx ->
            val v = bound.map { it.eval(row, ctx) }
            if (v.any { it == null }) emptyList() else when (t) {
                Int4 -> series((v[0] as Int).toLong(), (v[1] as Int).toLong(), (v.getOrNull(2) as Int?)?.toLong() ?: 1L).map { it.toInt() }
                Int8 -> series(v[0] as Long, v[1] as Long, v.getOrNull(2) as Long? ?: 1L)
                else -> numericSeries(v[0] as PgNumeric, v[1] as PgNumeric, v.getOrNull(2) as PgNumeric? ?: PgNumeric.Finite(BigDecimal.ONE))
            }
        }
    }

    private fun series(start: Long, stop: Long, step: Long): List<Long> {
        if (step == 0L) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "step size cannot equal zero")
        val out = ArrayList<Long>()
        var x = start
        while (if (step > 0) x <= stop else x >= stop) {
            out += x
            checkRows(out.size)
            val n = x + step
            if ((step > 0 && n < x) || (step < 0 && n > x)) break
            x = n
        }
        return out
    }

    private fun numericSeries(start: PgNumeric, stop: PgNumeric, step: PgNumeric): List<Any?> {
        if (start !is PgNumeric.Finite || stop !is PgNumeric.Finite || step !is PgNumeric.Finite) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "start, stop and step size must be finite")
        if (step.value.signum() == 0) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "step size cannot equal zero")
        val out = ArrayList<Any?>(); var x = start.value
        while (if (step.value.signum() > 0) x <= stop.value else x >= stop.value) { out += PgNumeric.Finite(x); checkRows(out.size); x = x.add(step.value) }
        return out
    }

    private fun temporalSeries(start: Long, stop: Long, step: PgInterval, tz: Boolean, zone: java.time.ZoneId): List<Any?> {
        if (step.months == 0 && step.days == 0 && step.micros == 0L) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "step size cannot equal zero")
        val sign = if (step.months < 0 || step.days < 0 || step.micros < 0) -1 else 1
        val endless = (sign > 0 && stop == PgTimestamp.INFINITY.micros && start != PgTimestamp.INFINITY.micros) ||
            (sign < 0 && stop == PgTimestamp.NEG_INFINITY.micros && start != PgTimestamp.NEG_INFINITY.micros)
        if (endless) {
            throw PgException("54000", "generate_series up to infinity would return more rows than fit in memory")
                .withDetail("Lethe builds the whole series before it applies LIMIT; use a finite end.")
        }
        val out = ArrayList<Any?>(); var x = start
        while (if (sign > 0) x <= stop else x >= stop) {
            out += PgTimestamp(x)
            checkRows(out.size)
            x = if (tz) DateTimeOps.addToInstant(x, step, zone) else DateTimeOps.addToLocal(x, step)
        }
        return out
    }

    /**
     * A series is built in memory (the server streams it), so one that would not fit is a program limit error at once, not an out-of-memory error after the
     * heap has been filled: `select generate_series(timestamp, 'infinity', '1 month') limit 10` would otherwise take the connection and its neighbours down.
     */
    private fun checkRows(size: Int) {
        if (size < MIN_ROWS || size < Runtime.getRuntime().maxMemory() / BYTES_PER_ROW) return
        throw PgException("54000", "generate_series would return more rows than fit in memory")
            .withDetail("Lethe builds the whole series before it applies LIMIT; use a smaller range.")
    }

    private const val MIN_ROWS = 1_000_000
    private const val BYTES_PER_ROW = 100L
}
