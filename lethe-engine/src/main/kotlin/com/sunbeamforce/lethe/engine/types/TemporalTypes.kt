// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

import java.nio.ByteBuffer
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.zone.ZoneRulesException

/** `date`: days since 2000-01-01 (the wire value); [INFINITY] and [NEG_INFINITY] are the special values. */
internal data class PgDate(val days: Int) { companion object { val INFINITY = PgDate(Int.MAX_VALUE); val NEG_INFINITY = PgDate(Int.MIN_VALUE) } }

/** `time`: microseconds since midnight, 0 to 86,400,000,000 inclusive (24:00:00 is valid). */
internal data class PgTime(val micros: Long)

/** `timestamp` and `timestamptz`: microseconds since 2000-01-01 00:00:00 (UTC for timestamptz); Long.MAX/MIN are the infinities. */
internal data class PgTimestamp(val micros: Long) { companion object { val INFINITY = PgTimestamp(Long.MAX_VALUE); val NEG_INFINITY = PgTimestamp(Long.MIN_VALUE) } }

/** Shared ISO date/time parsing and formatting for the temporal types. Inputs outside the supported grammar raise SQLSTATE 0A000, never a silent guess. */
internal object Temporal {
    const val EPOCH_DAYS = 10957L                 // 1970-01-01 to 2000-01-01
    const val USECS_PER_DAY = 86_400_000_000L
    const val USECS_PER_SEC = 1_000_000L
    private const val MIN_DATE_DAYS = -2_451_545L  // 4713-01-01 BC (Julian day 0) relative to 2000-01-01
    private const val MAX_DATE_DAYS = 2_145_031_948L // 5874897-12-31 AD

    fun unsupported(type: String, input: String): Nothing = throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "Lethe does not support this input format for type $type yet: \"$input\"")
    fun syntax(type: String, input: String): Nothing = throw PgException.invalidDatetime(type, input)
    fun range(type: String, input: String): Nothing = throw PgException(SqlState.DATETIME_FIELD_OVERFLOW, "date/time field value out of range: \"$input\"")

    fun isSpace(c: Char) = c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\u000b' || c == '\u000c'
    fun trim(s: String) = s.trim { isSpace(it) }

    private val datePart = Regex("^(\\d{3,7})-(\\d{1,2})-(\\d{1,2})$")

    /** Parses `YYYY-MM-DD` (year of 3 to 7 digits) into days since 2000-01-01; [bc] flips the era. */
    fun parseDate(s: String, bc: Boolean, type: String, input: String): Long {
        val m = datePart.matchEntire(s) ?: unsupported(type, input)
        val year = m.groupValues[1].toLong(); val month = m.groupValues[2].toInt(); val day = m.groupValues[3].toInt()
        if (year == 0L || month !in 1..12 || day < 1) range(type, input)
        val isoYear = if (bc) 1 - year else year
        val days = try {
            if (day > java.time.YearMonth.of(isoYear.toInt(), month).lengthOfMonth()) range(type, input)
            LocalDate.of(isoYear.toInt(), month, day).toEpochDay() - EPOCH_DAYS
        } catch (e: DateTimeException) { range(type, input) }
        if (days < MIN_DATE_DAYS || days > MAX_DATE_DAYS) throw PgException(SqlState.DATETIME_FIELD_OVERFLOW, "date out of range: \"$input\"")
        return days
    }

    private val timePart = Regex("^(\\d{1,2}):(\\d{1,2})(?::(\\d{1,2})(?:\\.(\\d+))?)?$")

    /** Parses `HH:MM[:SS[.ffffff]]` into microseconds since midnight (24:00:00 allowed). Fractions beyond six digits round half up. */
    fun parseTime(s: String, type: String, input: String): Long {
        val m = timePart.matchEntire(s) ?: unsupported(type, input)
        val h = m.groupValues[1].toInt(); val mi = m.groupValues[2].toInt(); val sec = m.groupValues[3].ifEmpty { "0" }.toInt()
        val frac = m.groupValues[4]
        var micros = if (frac.isEmpty()) 0L else java.math.BigDecimal("0.$frac").movePointRight(6).setScale(0, java.math.RoundingMode.HALF_EVEN).toLong()
        var secs = sec.toLong()
        if (micros >= USECS_PER_SEC) { micros -= USECS_PER_SEC; secs++ }
        if (h > 24 || mi > 59 || sec > 60) range(type, input)
        val total = ((h * 60L + mi) * 60L + secs) * USECS_PER_SEC + micros   // a leap second (:60) rolls into the next minute
        if (total > USECS_PER_DAY) range(type, input)
        return total
    }

    fun formatDate(days: Long): String {
        val d = LocalDate.ofEpochDay(days + EPOCH_DAYS)
        val bc = d.year <= 0
        val year = if (bc) 1 - d.year else d.year
        return "%04d-%02d-%02d%s".format(year, d.monthValue, d.dayOfMonth, if (bc) " BC" else "")
    }

    fun formatTime(micros: Long): String {
        val total = micros / USECS_PER_SEC; val frac = micros % USECS_PER_SEC
        val s = "%02d:%02d:%02d".format(total / 3600, total / 60 % 60, total % 60)
        return if (frac == 0L) s else s + "." + "%06d".format(frac).trimEnd('0')
    }
}

internal object Date : PgType(1082, "date", 4) {
    override fun parse(input: String, session: Session): Any {
        val s = Temporal.trim(input)
        when (s.lowercase()) { "infinity" -> return PgDate.INFINITY; "-infinity" -> return PgDate.NEG_INFINITY; "epoch" -> return PgDate(-Temporal.EPOCH_DAYS.toInt()) }
        SpecialTimes.local(s, session)?.let { return PgDate(Math.floorDiv(it, Temporal.USECS_PER_DAY).toInt()) }
        var (body, bc) = eraSplit(s)
        // a trailing time zone is accepted and ignored (pgjdbc sends dates as '2020-01-01 +06')
        val sp = body.indexOf(' ')
        if (sp > 0) { ZoneParsing.parse(body.substring(sp + 1), "date", input); body = body.substring(0, sp) }
        return PgDate(Temporal.parseDate(body, bc, "date", input).toInt())
    }
    override fun format(value: Any, session: Session): String {
        val d = value as PgDate
        return when (d) { PgDate.INFINITY -> "infinity"; PgDate.NEG_INFINITY -> "-infinity"; else -> Temporal.formatDate(d.days.toLong()) }
    }
    override fun encode(value: Any): ByteArray = ByteBuffer.allocate(4).putInt((value as PgDate).days).array()
    override fun decode(bytes: ByteArray): Any = PgDate(ByteBuffer.wrap(bytes).int)

    internal fun eraSplit(s: String): Pair<String, Boolean> {
        val m = Regex("^(.*?)\\s+(BC|AD)$", RegexOption.IGNORE_CASE).matchEntire(s) ?: return s to false
        return m.groupValues[1] to m.groupValues[2].equals("BC", ignoreCase = true)
    }
}

internal object Time : PgType(1083, "time without time zone", 8) {
    override fun parse(input: String, session: Session): Any {
        val s = Temporal.trim(input)
        if (s.lowercase() == "allballs") return PgTime(0)
        if (s.lowercase() == "now") return PgTime(Math.floorMod(SpecialTimes.local("now", session)!!, Temporal.USECS_PER_DAY))
        return PgTime(Temporal.parseTime(TimeTz.stripNumericZone(s), "time", input))
    }
    override fun format(value: Any, session: Session) = Temporal.formatTime((value as PgTime).micros)
    override fun encode(value: Any): ByteArray = ByteBuffer.allocate(8).putLong((value as PgTime).micros).array()
    override fun decode(bytes: ByteArray): Any = PgTime(ByteBuffer.wrap(bytes).long)
}

/** Splits a timestamp literal into date text, time text, era and the zone suffix (empty when absent). */
internal data class TsParts(val date: String, val time: String, val bc: Boolean, val zone: String)

/** The input words `now`, `today`, `tomorrow` and `yesterday` (the clock is the system clock at parse time). */
internal object SpecialTimes {
    private fun utcNow(): Long { val i = java.time.Instant.now(); return (i.epochSecond * 1_000_000L + i.nano / 1000) - Temporal.EPOCH_DAYS * Temporal.USECS_PER_DAY }

    /** Wall-clock microseconds since 2000-01-01 in the session zone for the word, or null if it is not one of them. */
    fun local(word: String, session: Session): Long? {
        val now = Timestamptz.toLocal(utcNow(), session.timeZone)
        val midnight = Math.floorDiv(now, Temporal.USECS_PER_DAY) * Temporal.USECS_PER_DAY
        return when (word.lowercase()) { "now" -> now; "today" -> midnight; "tomorrow" -> midnight + Temporal.USECS_PER_DAY; "yesterday" -> midnight - Temporal.USECS_PER_DAY; else -> null }
    }
}

internal object TimestampParsing {
    private val ts = Regex("^(\\S+?)[ T](\\d{1,2}:\\d{1,2}(?::\\d{1,2}(?:\\.\\d+)?)?)\\s*(.*)$")

    fun split(s: String, type: String, input: String): TsParts {
        val m = ts.matchEntire(s) ?: run {
            // a date alone is midnight of that day
            Regex("^(\\d+-\\d{1,2}-\\d{1,2})\\s*([+-]\\d{1,2}(?::?\\d{2})?)$").matchEntire(s)?.let { return TsParts(it.groupValues[1], "00:00:00", false, it.groupValues[2]) }
            Regex("^(\\d+-\\d{1,2}-\\d{1,2})\\s+(?!BC$|AD$)([A-Za-z][A-Za-z0-9_/+-]*)$", RegexOption.IGNORE_CASE).matchEntire(s)?.let { return TsParts(it.groupValues[1], "00:00:00", false, it.groupValues[2]) }
            val d = Regex("^(\\S+?)(?:\\s+(BC|AD))?$", RegexOption.IGNORE_CASE).matchEntire(s) ?: Temporal.unsupported(type, input)
            return TsParts(d.groupValues[1], "00:00:00", d.groupValues[2].equals("BC", ignoreCase = true), "")
        }
        var rest = m.groupValues[3].trim()
        var bc = false
        val era = Regex("^(.*?)\\s*\\b(BC|AD)$", RegexOption.IGNORE_CASE).matchEntire(rest)
        if (era != null) { bc = era.groupValues[2].equals("BC", ignoreCase = true); rest = era.groupValues[1].trim() }
        return TsParts(m.groupValues[1], m.groupValues[2], bc, rest)
    }

    /** Local date-time microseconds since 2000-01-01 for the date and time text. */
    fun localMicros(p: TsParts, type: String, input: String, checkRange: Boolean = true): Long {
        val days = Temporal.parseDate(p.date, p.bc, type, input)
        val micros = Temporal.parseTime(p.time, type, input)
        if (micros == Temporal.USECS_PER_DAY) { /* 24:00:00 rolls to the next day */ }
        val total = try { Math.addExact(Math.multiplyExact(days, Temporal.USECS_PER_DAY), micros) } catch (e: ArithmeticException) { throw PgException(SqlState.DATETIME_FIELD_OVERFLOW, "timestamp out of range: \"$input\"") }
        // timestamp range: 4713 BC to 294276 AD
        if (checkRange && (total < -211_813_488_000_000_000L || total >= 9_223_371_331_200_000_000L)) throw PgException(SqlState.DATETIME_FIELD_OVERFLOW, "timestamp out of range: \"$input\"")
        return total
    }

    fun formatLocal(micros: Long): String {
        val days = Math.floorDiv(micros, Temporal.USECS_PER_DAY); val tod = Math.floorMod(micros, Temporal.USECS_PER_DAY)
        return Temporal.formatDate(days) .let { d -> val bc = d.endsWith(" BC"); val base = if (bc) d.removeSuffix(" BC") else d; base + " " + Temporal.formatTime(tod) + if (bc) " BC" else "" }
    }
}

internal object Timestamp : PgType(1114, "timestamp without time zone", 8) {
    override fun parse(input: String, session: Session): Any {
        val s = Temporal.trim(input)
        when (s.lowercase()) { "infinity" -> return PgTimestamp.INFINITY; "-infinity" -> return PgTimestamp.NEG_INFINITY; "epoch" -> return PgTimestamp(-Temporal.EPOCH_DAYS * Temporal.USECS_PER_DAY) }
        SpecialTimes.local(s, session)?.let { return PgTimestamp(it) }
        val p = TimestampParsing.split(s, "timestamp", input)
        if (p.zone.isNotEmpty()) ZoneParsing.parse(p.zone, "timestamp", input)   // a zone is validated and then ignored, as Postgres does
        return PgTimestamp(TimestampParsing.localMicros(p, "timestamp", input))
    }
    override fun format(value: Any, session: Session): String {
        val t = value as PgTimestamp
        return when (t) { PgTimestamp.INFINITY -> "infinity"; PgTimestamp.NEG_INFINITY -> "-infinity"; else -> TimestampParsing.formatLocal(t.micros) }
    }
    override fun encode(value: Any): ByteArray = ByteBuffer.allocate(8).putLong((value as PgTimestamp).micros).array()
    override fun decode(bytes: ByteArray): Any = PgTimestamp(ByteBuffer.wrap(bytes).long)
}

/** Time-zone suffix of a timestamptz literal: `Z`, numeric offsets (`+06`, `+0600`, `+06:00`, `-05:30:15`), `UTC`/`GMT`, and IANA names. Abbreviations like PST are unsupported. */
internal object ZoneParsing {
    private val offset = Regex("^([+-])(\\d{1,2})(?::?(\\d{2}))?(?::?(\\d{2}))?$")

    fun parse(z: String, type: String, input: String): ZoneId {
        val s = z.trim()
        if (s.equals("z", true) || s.equals("utc", true) || s.equals("gmt", true) || s.equals("zulu", true)) return ZoneOffset.UTC
        val m = offset.matchEntire(s)
        if (m != null) {
            val h = m.groupValues[2].toInt(); val mi = m.groupValues[3].ifEmpty { "0" }.toInt(); val sec = m.groupValues[4].ifEmpty { "0" }.toInt()
            if (mi > 59 || sec > 59) Temporal.range(type, input)
            if (h > 15 || (h == 15 && (mi > 59))) throw PgException(SqlState.INVALID_TIME_ZONE_DISPLACEMENT_VALUE, "time zone displacement out of range: \"$input\"")
            val total = h * 3600 + mi * 60 + sec
            return ZoneOffset.ofTotalSeconds(if (m.groupValues[1] == "-") -total else total)
        }
        if (s.contains('/') || s.matches(Regex("[A-Za-z_]+"))) {
            // IANA names are case-insensitive in Postgres; match against the JDK's region list
            val id = ZoneId.getAvailableZoneIds().firstOrNull { it.equals(s, ignoreCase = true) }
            if (id != null && s.contains('/')) return ZoneId.of(id)
            if (id != null && s.length > 4) return ZoneId.of(id)
        }
        Temporal.unsupported(type, input)
    }
}

internal object Timestamptz : PgType(1184, "timestamp with time zone", 8) {
    override fun parse(input: String, session: Session): Any {
        val s = Temporal.trim(input)
        when (s.lowercase()) { "infinity" -> return PgTimestamp.INFINITY; "-infinity" -> return PgTimestamp.NEG_INFINITY; "epoch" -> return PgTimestamp(-Temporal.EPOCH_DAYS * Temporal.USECS_PER_DAY) }
        SpecialTimes.local(s, session)?.let { return PgTimestamp(toUtc(it, session.timeZone, input)) }
        val p = TimestampParsing.split(s, "timestamp with time zone", input)
        val local = TimestampParsing.localMicros(p, "timestamp with time zone", input, checkRange = false)
        val zone = if (p.zone.isEmpty()) session.timeZone else ZoneParsing.parse(p.zone, "timestamp with time zone", input)
        return PgTimestamp(toUtc(local, zone, input))
    }

    internal fun toUtc(localMicros: Long, zone: ZoneId, input: String): Long {
        val days = Math.floorDiv(localMicros, Temporal.USECS_PER_DAY); val tod = Math.floorMod(localMicros, Temporal.USECS_PER_DAY)
        val ldt = try { LocalDateTime.of(LocalDate.ofEpochDay(days + Temporal.EPOCH_DAYS), java.time.LocalTime.ofNanoOfDay(tod * 1000)) } catch (e: DateTimeException) { throw PgException(SqlState.DATETIME_FIELD_OVERFLOW, "timestamp out of range: \"$input\"") }
        val offsetSecs = try { zone.rules.getValidOffsets(ldt).lastOrNull()?.totalSeconds ?: zone.rules.getOffset(ldt.minusHours(1)).totalSeconds.let { before ->
            // in a spring-forward gap Postgres uses the offset in force before the transition
            before } } catch (e: ZoneRulesException) { Temporal.unsupported("timestamp with time zone", input) }
        val result = localMicros - offsetSecs * Temporal.USECS_PER_SEC
        if (result < -211_813_488_000_000_000L || result >= 9_223_371_331_200_000_000L) throw PgException(SqlState.DATETIME_FIELD_OVERFLOW, "timestamp out of range: \"$input\"")
        return result
    }

    /** Local wall-clock microseconds (since 2000-01-01) of a UTC instant in [zone]. */
    internal fun toLocal(utcMicros: Long, zone: ZoneId): Long {
        val utcSecs = Math.floorDiv(utcMicros, Temporal.USECS_PER_SEC) + 946_684_800L
        return utcMicros + zone.rules.getOffset(Instant.ofEpochSecond(utcSecs)).totalSeconds * Temporal.USECS_PER_SEC
    }

    override fun format(value: Any, session: Session): String {
        val t = value as PgTimestamp
        if (t == PgTimestamp.INFINITY) return "infinity"
        if (t == PgTimestamp.NEG_INFINITY) return "-infinity"
        val utcSecs = Math.floorDiv(t.micros, Temporal.USECS_PER_SEC) + 946_684_800L
        val off = session.timeZone.rules.getOffset(Instant.ofEpochSecond(utcSecs)).totalSeconds
        val local = TimestampParsing.formatLocal(t.micros + off * Temporal.USECS_PER_SEC)
        val bc = local.endsWith(" BC"); val base = if (bc) local.removeSuffix(" BC") else local
        val abs = Math.abs(off)
        val h = abs / 3600; val m = abs / 60 % 60; val sec = abs % 60
        val z = (if (off < 0) "-" else "+") + "%02d".format(h) + (if (m != 0 || sec != 0) ":%02d".format(m) else "") + (if (sec != 0) ":%02d".format(sec) else "")
        return base + z + if (bc) " BC" else ""
    }
    override fun encode(value: Any): ByteArray = ByteBuffer.allocate(8).putLong((value as PgTimestamp).micros).array()
    override fun decode(bytes: ByteArray): Any = PgTimestamp(ByteBuffer.wrap(bytes).long)
}
