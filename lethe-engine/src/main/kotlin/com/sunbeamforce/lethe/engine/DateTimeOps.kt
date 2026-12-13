// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset

/** Date and time arithmetic: interval addition with calendar months, differences, `age`, `date_trunc`, `extract` and `AT TIME ZONE`. */
internal object DateTimeOps {
    private const val DAY = 86_400_000_000L
    private const val EPOCH_OFFSET_DAYS = 10957L          // 1970-01-01 to 2000-01-01

    internal fun localDateTime(micros: Long): LocalDateTime =
        LocalDateTime.of(LocalDate.ofEpochDay(Math.floorDiv(micros, DAY) + EPOCH_OFFSET_DAYS), LocalTime.ofNanoOfDay(Math.floorMod(micros, DAY) * 1000))

    private fun toMicros(l: LocalDateTime): Long = (l.toLocalDate().toEpochDay() - EPOCH_OFFSET_DAYS) * DAY + l.toLocalTime().toNanoOfDay() / 1000

    private fun outOfRange(): Nothing = throw PgException(SqlState.DATETIME_FIELD_OVERFLOW, "timestamp out of range")

    /** Local wall-clock timestamp [micros] plus [iv]: months first (day clamped to the month's end), then days, then the time part. */
    fun addToLocal(micros: Long, iv: PgInterval, sign: Int = 1): Long = try {
        var l = localDateTime(micros)
        l = l.plusMonths(sign.toLong() * iv.months).plusDays(sign.toLong() * iv.days)
        Math.addExact(toMicros(l), sign * iv.micros)
    } catch (e: ArithmeticException) { outOfRange() } catch (e: java.time.DateTimeException) { outOfRange() }

    /** timestamptz plus interval: the month and day parts are applied on the wall clock of [zone], so crossing a DST change keeps the local time. */
    fun addToInstant(utcMicros: Long, iv: PgInterval, zone: ZoneId, sign: Int = 1): Long {
        val local = Timestamptz.toLocal(utcMicros, zone)
        val shifted = addToLocal(local, PgInterval(iv.months, iv.days, 0), sign)
        return try { Math.addExact(Timestamptz.toUtc(shifted, zone, "timestamp"), Math.multiplyExact(sign.toLong(), iv.micros)) } catch (e: ArithmeticException) { throw PgException(SqlState.DATETIME_FIELD_OVERFLOW, "timestamp out of range") }
    }

    /** `a - b` for timestamps: whole days plus the time remainder (no month part). */
    fun difference(a: Long, b: Long): PgInterval { val d = try { Math.subtractExact(a, b) } catch (e: ArithmeticException) { throw PgException(SqlState.DATETIME_FIELD_OVERFLOW, "interval out of range") }; return PgInterval(0, (d / DAY).toInt(), d % DAY) }

    fun multiply(iv: PgInterval, factor: Double): PgInterval = try { multiply0(iv, factor) } catch (e: ArithmeticException) { throw PgException(SqlState.DATETIME_FIELD_OVERFLOW, "interval out of range") }

    private fun multiply0(iv: PgInterval, factor: Double): PgInterval {
        fun check(v: Double): Int { if (v.isNaN() || v < Int.MIN_VALUE || v > Int.MAX_VALUE) throw PgException(SqlState.DATETIME_FIELD_OVERFLOW, "interval out of range"); return v.toInt() }
        val monthD = iv.months * factor; val months = check(monthD)
        val dayD = iv.days * factor; var days = check(dayD)
        var monthRemainderDays = (iv.months * factor - months) * 30
        monthRemainderDays = Math.rint(monthRemainderDays * 1_000_000) / 1_000_000
        var secRemainder = (iv.days * factor - days + monthRemainderDays - monthRemainderDays.toInt()) * 86400
        secRemainder = Math.rint(secRemainder * 1_000_000) / 1_000_000
        if (Math.abs(secRemainder) >= 86400) { days += (secRemainder / 86400).toInt(); secRemainder -= (secRemainder / 86400).toInt() * 86400.0 }
        days = Math.addExact(days, monthRemainderDays.toInt())
        val micros = Math.rint(iv.micros * factor + secRemainder * 1_000_000)
        if (micros.isNaN() || Math.abs(micros) >= 9.2233720368547758E18) throw PgException(SqlState.DATETIME_FIELD_OVERFLOW, "interval out of range")
        return PgInterval(months, days, micros.toLong())
    }

    /** `age(a, b)`: a symbolic interval of years, months, days and time, borrowing day counts from the earlier month. */
    fun age(a: Long, b: Long): PgInterval {
        val invert = a < b
        val hi = localDateTime(if (invert) b else a); val lo = localDateTime(if (invert) a else b)
        var year = hi.year - lo.year; var mon = hi.monthValue - lo.monthValue; var day = hi.dayOfMonth - lo.dayOfMonth
        var time = (hi.toLocalTime().toNanoOfDay() - lo.toLocalTime().toNanoOfDay()) / 1000
        if (time < 0) { time += DAY; day-- }
        while (day < 0) { day += lo.toLocalDate().lengthOfMonth(); mon-- }
        while (mon < 0) { mon += 12; year-- }
        val s = if (invert) -1 else 1
        return PgInterval(s * (year * 12 + mon), s * day, s * time)
    }

    private val fields = setOf("microseconds", "milliseconds", "second", "minute", "hour", "day", "week", "month", "quarter", "year", "decade", "century", "millennium")

    /** `date_trunc(field, interval)`: the fields below the named one are dropped; weeks do not exist for intervals. */
    fun truncInterval(field: String, iv: PgInterval): PgInterval {
        val hour = 3_600_000_000L; val minute = 60_000_000L; val second = 1_000_000L
        return when (field.lowercase()) {
            "microseconds", "microsecond" -> iv
            "milliseconds", "millisecond" -> PgInterval(iv.months, iv.days, iv.micros / 1000 * 1000)
            "second" -> PgInterval(iv.months, iv.days, iv.micros / second * second)
            "minute" -> PgInterval(iv.months, iv.days, iv.micros / minute * minute)
            "hour" -> PgInterval(iv.months, iv.days, iv.micros / hour * hour)
            "day" -> PgInterval(iv.months, iv.days, 0)
            "month" -> PgInterval(iv.months, 0, 0)
            "quarter" -> PgInterval(iv.months / 3 * 3, 0, 0)
            "year" -> PgInterval(iv.months / 12 * 12, 0, 0)
            "decade" -> PgInterval(iv.months / 120 * 120, 0, 0)
            "century" -> PgInterval(iv.months / 1200 * 1200, 0, 0)
            "millennium" -> PgInterval(iv.months / 12000 * 12000, 0, 0)
            else -> throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "unit \"$field\" not supported for type interval")
        }
    }

    /** `date_trunc(field, local)` on a wall-clock timestamp. */
    fun truncLocal(field: String, micros: Long): Long {
        val f = field.lowercase()
        if (f !in fields) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "unit \"$field\" not recognized for type timestamp")
        val l = localDateTime(micros)
        val r: LocalDateTime = when (f) {
            "microseconds" -> return micros
            "milliseconds" -> return Math.floorDiv(micros, 1000L) * 1000L
            "second" -> l.withNano(0)
            "minute" -> l.withSecond(0).withNano(0)
            "hour" -> l.withMinute(0).withSecond(0).withNano(0)
            "day" -> l.toLocalDate().atStartOfDay()
            "week" -> l.toLocalDate().minusDays((l.dayOfWeek.value - 1).toLong()).atStartOfDay()
            "month" -> l.toLocalDate().withDayOfMonth(1).atStartOfDay()
            "quarter" -> l.toLocalDate().withDayOfMonth(1).withMonth((l.monthValue - 1) / 3 * 3 + 1).atStartOfDay()
            "year" -> l.toLocalDate().withDayOfYear(1).atStartOfDay()
            "decade" -> LocalDate.of(Math.floorDiv(l.year, 10) * 10, 1, 1).atStartOfDay()
            "century" -> LocalDate.of(if (l.year > 0) (l.year - 1) / 100 * 100 + 1 else l.year / 100 * 100 - 99, 1, 1).atStartOfDay()
            else -> LocalDate.of(if (l.year > 0) (l.year - 1) / 1000 * 1000 + 1 else l.year / 1000 * 1000 - 999, 1, 1).atStartOfDay()
        }
        return toMicros(r)
    }

    /** `extract(field from local)`; [utcMicros] is the absolute instant (for `epoch`). Returns a numeric. */
    fun extract(field: String, local: Long, utcMicros: Long?): PgNumeric {
        val f = field.lowercase()
        val l = localDateTime(local)
        fun n(v: Long, scale: Int = 0) = PgNumeric.Finite(java.math.BigDecimal.valueOf(v).setScale(scale))
        fun frac(micros: Long, scale: Int) = PgNumeric.Finite(java.math.BigDecimal.valueOf(micros, 6).setScale(scale, java.math.RoundingMode.HALF_UP))
        val microOfMinute = l.second * 1_000_000L + l.nano / 1000
        return when (f) {
            "year", "years" -> n(if (l.year > 0) l.year.toLong() else (l.year - 1).toLong())
            "month", "months", "mon" -> n(l.monthValue.toLong())
            "day", "days" -> n(l.dayOfMonth.toLong())
            "hour", "hours" -> n(l.hour.toLong())
            "minute", "minutes", "min" -> n(l.minute.toLong())
            "second", "seconds", "sec" -> frac(microOfMinute, 6)
            "milliseconds", "millisecond", "msec" -> PgNumeric.Finite(java.math.BigDecimal.valueOf(microOfMinute, 3))
            "microseconds", "microsecond", "usec" -> n(microOfMinute)
            "quarter" -> n(((l.monthValue - 1) / 3 + 1).toLong())
            "dow" -> n((l.dayOfWeek.value % 7).toLong())
            "isodow" -> n(l.dayOfWeek.value.toLong())
            "doy" -> n(l.dayOfYear.toLong())
            "week" -> n(l.toLocalDate().get(java.time.temporal.IsoFields.WEEK_OF_WEEK_BASED_YEAR).toLong())
            "isoyear" -> n(l.toLocalDate().get(java.time.temporal.IsoFields.WEEK_BASED_YEAR).toLong())
            "decade" -> n(Math.floorDiv(l.year, 10).toLong())
            "century" -> n(if (l.year > 0) ((l.year + 99) / 100).toLong() else -((-l.year) / 100 + 1).toLong())
            "millennium" -> n(if (l.year > 0) ((l.year + 999) / 1000).toLong() else -((-l.year) / 1000 + 1).toLong())
            "julian" -> PgNumeric.Finite(java.math.BigDecimal.valueOf(l.toLocalDate().toEpochDay() + 2440588L).add(java.math.BigDecimal.valueOf(l.toLocalTime().toNanoOfDay() / 1000, 6).divide(java.math.BigDecimal.valueOf(86_400L), 6, java.math.RoundingMode.HALF_UP)).let { if (l.toLocalTime().toNanoOfDay() == 0L) it.setScale(0) else it })
            "timezone", "timezone_hour", "timezone_minute" -> {
                if (utcMicros == null) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "unit \"$field\" not supported for type timestamp without time zone")
                val secs = (local - utcMicros) / 1_000_000L
                n(when (f) { "timezone" -> secs; "timezone_hour" -> secs / 3600; else -> (secs % 3600) / 60 })
            }
            "epoch" -> { val m = utcMicros ?: local; PgNumeric.Finite(java.math.BigDecimal.valueOf(m + EPOCH_OFFSET_DAYS * DAY, 6)) }
            else -> throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "unit \"$field\" not supported for type timestamp")
        }
    }

    /** `extract(field from interval)`: years and months, days and the time part are separate fields, as PostgreSQL keeps them. */
    fun extractInterval(field: String, iv: PgInterval): PgNumeric {
        val f = field.lowercase()
        fun n(v: Long) = PgNumeric.Finite(java.math.BigDecimal.valueOf(v).setScale(0))
        val years = (iv.months / 12).toLong(); val months = (iv.months % 12).toLong(); val micros = iv.micros
        val hours = micros / 3_600_000_000L; val minutes = (micros / 60_000_000L) % 60; val microOfMinute = micros % 60_000_000L
        return when (f) {
            "year", "years" -> n(years); "month", "months", "mon" -> n(months); "day", "days" -> n(iv.days.toLong()); "hour", "hours" -> n(hours); "minute", "minutes", "min" -> n(minutes)
            "second", "seconds", "sec" -> PgNumeric.Finite(java.math.BigDecimal.valueOf(microOfMinute, 6))
            "milliseconds", "millisecond", "msec" -> PgNumeric.Finite(java.math.BigDecimal.valueOf(microOfMinute, 3))
            "microseconds", "microsecond", "usec" -> n(microOfMinute)
            "quarter" -> n(months / 3 + 1); "decade" -> n(years / 10); "century" -> n(years / 100); "millennium" -> n(years / 1000)
            "epoch" -> PgNumeric.Finite(java.math.BigDecimal.valueOf(years * 31_557_600L + months * 2_592_000L + iv.days * 86_400L).add(java.math.BigDecimal.valueOf(micros, 6)).setScale(6))
            else -> throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "unit \"$field\" not supported for type interval")
        }
    }

    /** `extract(field from time)`. */
    fun extractTime(field: String, micros: Long): PgNumeric {
        val f = field.lowercase()
        fun n(v: Long) = PgNumeric.Finite(java.math.BigDecimal.valueOf(v).setScale(0))
        val microOfMinute = micros % 60_000_000L
        return when (f) {
            "hour", "hours" -> n(micros / 3_600_000_000L); "minute", "minutes", "min" -> n((micros / 60_000_000L) % 60)
            "second", "seconds", "sec" -> PgNumeric.Finite(java.math.BigDecimal.valueOf(microOfMinute, 6))
            "milliseconds", "millisecond", "msec" -> PgNumeric.Finite(java.math.BigDecimal.valueOf(microOfMinute, 3))
            "microseconds", "microsecond", "usec" -> n(microOfMinute)
            "epoch" -> PgNumeric.Finite(java.math.BigDecimal.valueOf(micros, 6))
            else -> throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "unit \"$field\" not supported for type time without time zone")
        }
    }

    private val posixOffset = Regex("""([+-])(\d{1,2})(?::?(\d{2}))?(?::?(\d{2}))?""")

    /** A zone given as text: a region name, UTC, or a POSIX-style offset, whose sign counts hours west of Greenwich (so `+05:30` is 5:30 behind UTC). */
    fun zone(name: String): ZoneId =
        if (name.equals("utc", true) || name.equals("z", true)) ZoneOffset.UTC
        else if (posixOffset.matches(name.trim())) {
            val m = posixOffset.matchEntire(name.trim())!!
            val secs = m.groupValues[2].toInt() * 3600 + (m.groupValues[3].ifEmpty { "0" }.toInt()) * 60 + m.groupValues[4].ifEmpty { "0" }.toInt()
            ZoneOffset.ofTotalSeconds(if (m.groupValues[1] == "+") -secs else secs)
        }
        else ZoneId.getAvailableZoneIds().firstOrNull { it.equals(name, true) }?.let { ZoneId.of(it) } ?: throw PgException(SqlState.INVALID_PARAMETER_VALUE, "time zone \"$name\" not recognized")
}
