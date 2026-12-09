// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import java.time.*
import java.time.format.TextStyle
import java.util.Locale

/** The template patterns of `to_char`, `to_date` and `to_timestamp` (the date and time ones): formatting a timestamp and reading one back. */
internal object DateFormat {
    private val MONTHS = listOf("January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December")
    private val DAYS = listOf("Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday")
    private val ROMAN = listOf("I", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX", "X", "XI", "XII")

    /** Pattern keywords, longest first so that `HH24` wins over `HH` and `MONTH` over `MON`. */
    private val KEYWORDS = listOf("Y,YYY", "IYYY", "YYYY", "IDDD", "HH24", "HH12", "MONTH", "TZH", "TZM", "SSSSS", "SSSS", "A.M.", "P.M.", "B.C.", "A.D.", "DDD", "IYY", "YYY", "MON", "DAY",
        "FF1", "FF2", "FF3", "FF4", "FF5", "FF6", "WW", "IW", "ID", "IY", "CC", "MM", "DD", "HH", "MI", "SS", "MS", "US", "YY", "AM", "PM", "BC", "AD", "DY", "TZ", "OF", "RM", "Q", "W", "J", "D", "I", "Y")

    private class Token(val kw: String?, val raw: String, val fm: Boolean, val th: String?)

    private fun tokenize(fmt: String): List<Token> {
        val out = ArrayList<Token>(); var i = 0
        while (i < fmt.length) {
            if (fmt[i] == '"') {
                val lit = StringBuilder(); i++
                while (i < fmt.length && fmt[i] != '"') { if (fmt[i] == '\\' && i + 1 < fmt.length) i++; lit.append(fmt[i]); i++ }
                out += Token(null, lit.toString(), false, null); i++; continue
            }
            var fm = false
            if (fmt.regionMatches(i, "FM", 0, 2, ignoreCase = true)) { fm = true; i += 2 }
            if (fmt.regionMatches(i, "FX", 0, 2, ignoreCase = true)) { i += 2; continue }
            val kw = KEYWORDS.firstOrNull { fmt.regionMatches(i, it, 0, it.length, ignoreCase = true) }
            if (kw == null) { out += Token(null, fmt[i].toString(), false, null); i++; continue }
            val raw = fmt.substring(i, i + kw.length); i += kw.length
            var th: String? = null
            if (i + 1 < fmt.length && fmt.regionMatches(i, "TH", 0, 2, ignoreCase = true)) { th = fmt.substring(i, i + 2); i += 2 }
            out += Token(kw, raw, fm, th)
        }
        return out
    }

    private fun caseOf(raw: String, text: String): String = when {
        raw.all { !it.isLetter() || it.isUpperCase() } -> text.uppercase()
        raw.first().isUpperCase() -> text.lowercase().replaceFirstChar { it.uppercase() }
        else -> text.lowercase()
    }

    private fun ordinal(n: Long, th: String): String {
        val a = Math.abs(n); val s = if (a % 100 in 11..13) "th" else when (a % 10) { 1L -> "st"; 2L -> "nd"; 3L -> "rd"; else -> "th" }
        return if (th.first().isUpperCase()) s.uppercase() else s
    }

    /** `to_char` for a timestamp: [local] is the wall-clock time; [zone] and [offsetSeconds] describe the zone for timestamptz (null for timestamp and date). */
    /** `to_char(interval, pattern)`: the fields of the interval (hours are not folded into days) under the date and time keywords that make sense for it. */
    fun formatInterval(iv: PgInterval, fmt: String): String {
        val years = iv.months / 12; val months = iv.months % 12
        val totalMicros = iv.micros; val neg = totalMicros < 0
        val a = Math.abs(totalMicros)
        val hours = a / 3_600_000_000L; val minutes = (a / 60_000_000L) % 60; val seconds = (a / 1_000_000L) % 60; val micros = a % 1_000_000L
        val sb = StringBuilder()
        for (t in tokenize(fmt)) {
            val kw = t.kw?.uppercase()
            if (kw == null) { sb.append(t.raw); continue }
            fun num(v: Long, width: Int, signed: Boolean = false): String { val s = Math.abs(v).toString(); val body = if (t.fm) s else s.padStart(width, '0'); return (if (v < 0 || signed && neg) "-" else "") + body }
            when (kw) {
                "YYYY" -> sb.append(num(years.toLong(), 4)); "YYY" -> sb.append(num((years % 1000).toLong(), 3)); "YY" -> sb.append(num((years % 100).toLong(), 2))
                "MM" -> sb.append(num(months.toLong(), 2)); "DD" -> sb.append(num(iv.days.toLong(), 2))
                "HH24" -> sb.append(num(hours, 2, true)); "HH12", "HH" -> sb.append(num(if (hours % 12 == 0L) 12 else hours % 12, 2, true))
                "MI" -> sb.append(num(minutes, 2)); "SS" -> sb.append(num(seconds, 2)); "MS" -> sb.append(num(micros / 1000, 3)); "US" -> sb.append(num(micros, 6))
                "FF1", "FF2", "FF3", "FF4", "FF5", "FF6" -> sb.append(micros.toString().padStart(6, '0').substring(0, kw[2] - '0'))
                "SSSS", "SSSSS" -> sb.append(num(hours * 3600 + minutes * 60 + seconds, 5))
                "AM", "PM", "A.M.", "P.M." -> sb.append(if (hours % 24 >= 12) (if (kw.contains('.')) "P.M." else "PM") else (if (kw.contains('.')) "A.M." else "AM"))
                else -> throw PgException(SqlState.INVALID_DATETIME_FORMAT.let { "22007" }, "invalid format specification for an interval value").also { it.hint = "Intervals are not tied to specific calendar dates." }
            }
        }
        return sb.toString()
    }

    fun format(local: LocalDateTime, fmt: String, zone: ZoneId?, offsetSeconds: Int?): String {
        val sb = StringBuilder()
        val year = local.year; val era = if (year <= 0) 1 - year else year
        val hour = local.hour; val h12 = if (hour % 12 == 0) 12 else hour % 12
        val micros = local.nano / 1000
        val dow = local.dayOfWeek.value % 7                    // Sunday = 0
        val doy = local.dayOfYear
        val isoWeek = local.get(java.time.temporal.IsoFields.WEEK_OF_WEEK_BASED_YEAR); val isoYear = local.get(java.time.temporal.IsoFields.WEEK_BASED_YEAR)
        for (t in tokenize(fmt)) {
            if (t.kw == null) { sb.append(t.raw); continue }
            fun num(v: Long, width: Int): String { val s = Math.abs(v).toString(); val body = if (t.fm) s else s.padStart(width, '0'); val r = (if (v < 0) "-" else "") + body; return if (t.th != null) r + ordinal(v, t.th) else r }
            fun name(s: String, pad: Int): String = caseOf(t.raw, s).let { if (t.fm) it else it.padEnd(pad) }
            val kw = t.kw.uppercase()
            sb.append(when (kw) {
                "Y,YYY" -> (era / 1000).toString() + "," + (era % 1000).toString().padStart(3, '0')
                "YYYY" -> if (t.fm) era.toString() else era.toString().padStart(4, '0')
                "YYY" -> num((era % 1000).toLong(), 3); "YY" -> num((era % 100).toLong(), 2); "Y" -> num((era % 10).toLong(), 1)
                "IYYY" -> num(isoYear.toLong().let { if (it <= 0) 1 - it else it } , 4); "IYY" -> num((isoYear % 1000).toLong(), 3); "IY" -> num((isoYear % 100).toLong(), 2); "I" -> num((isoYear % 10).toLong(), 1)
                "MM" -> num(local.monthValue.toLong(), 2)
                "MONTH" -> name(MONTHS[local.monthValue - 1], 9)
                "MON" -> caseOf(t.raw, MONTHS[local.monthValue - 1].take(3))
                "DD" -> num(local.dayOfMonth.toLong(), 2); "DDD" -> num(doy.toLong(), 3); "IDDD" -> num(((isoWeek - 1) * 7 + local.dayOfWeek.value).toLong(), 3)
                "D" -> num(dow + 1L, 1); "ID" -> num(local.dayOfWeek.value.toLong(), 1)
                "DAY" -> name(DAYS[dow], 9)
                "DY" -> caseOf(t.raw, DAYS[dow].take(3))
                "W" -> num(((local.dayOfMonth - 1) / 7 + 1).toLong(), 1); "WW" -> num(((doy - 1) / 7 + 1).toLong(), 2); "IW" -> num(isoWeek.toLong(), 2)
                "CC" -> num(if (year > 0) ((year + 99) / 100).toLong() else -((-year + 99) / 100).toLong(), 2)
                "Q" -> num(((local.monthValue - 1) / 3 + 1).toLong(), 1)
                "J" -> num(local.toLocalDate().toEpochDay() + 2440588L, 7)
                "HH", "HH12" -> num(h12.toLong(), 2); "HH24" -> num(hour.toLong(), 2); "MI" -> num(local.minute.toLong(), 2); "SS" -> num(local.second.toLong(), 2)
                "MS" -> num((micros / 1000).toLong(), 3); "US" -> num(micros.toLong(), 6)
                "FF1" -> (micros / 100000).toString(); "FF2" -> (micros / 10000).toString().padStart(2, '0'); "FF3" -> (micros / 1000).toString().padStart(3, '0')
                "FF4" -> (micros / 100).toString().padStart(4, '0'); "FF5" -> (micros / 10).toString().padStart(5, '0'); "FF6" -> micros.toString().padStart(6, '0')
                "SSSS", "SSSSS" -> num(local.toLocalTime().toSecondOfDay().toLong(), 5)
                "AM", "PM" -> if (hour < 12) caseOf(t.raw, "AM") else caseOf(t.raw, "PM")
                "A.M.", "P.M." -> if (hour < 12) caseOf(t.raw, "A.M.") else caseOf(t.raw, "P.M.")
                "BC", "AD" -> caseOf(t.raw, if (year <= 0) "BC" else "AD")
                "B.C.", "A.D." -> caseOf(t.raw, if (year <= 0) "B.C." else "A.D.")
                "RM" -> caseOf(t.raw, ROMAN[local.monthValue - 1]).let { if (t.fm) it else it.padEnd(4) }
                "TZ" -> zoneAbbreviation(zone, local, offsetSeconds).let { if (t.raw[0].isLowerCase()) it.lowercase() else it }
                "TZH" -> offsetSeconds?.let { (if (it < 0) "-" else "+") + (Math.abs(it) / 3600).toString().padStart(2, '0') } ?: ""
                "TZM" -> offsetSeconds?.let { (Math.abs(it) / 60 % 60).toString().padStart(2, '0') } ?: ""
                "OF" -> offsetSeconds?.let { val h = Math.abs(it) / 3600; val m = Math.abs(it) / 60 % 60; (if (it < 0) "-" else "+") + h.toString().padStart(2, '0') + if (m != 0) ":" + m.toString().padStart(2, '0') else "" } ?: ""
                else -> t.raw
            })
        }
        return sb.toString()
    }

    private fun zoneAbbreviation(zone: ZoneId?, local: LocalDateTime, offsetSeconds: Int?): String {
        if (zone == null || offsetSeconds == null) return ""
        if (zone == ZoneOffset.UTC || zone.id == "UTC" || zone.id == "Z") return "UTC"
        val short = zone.getDisplayName(TextStyle.SHORT, Locale.ENGLISH)
        val daylight = zone.rules.isDaylightSavings(local.toInstant(ZoneOffset.ofTotalSeconds(offsetSeconds)))
        val tz = java.util.TimeZone.getTimeZone(zone).getDisplayName(daylight, java.util.TimeZone.SHORT, Locale.ENGLISH)
        return if (tz.startsWith("GMT")) { val h = Math.abs(offsetSeconds) / 3600; val m = Math.abs(offsetSeconds) / 60 % 60; (if (offsetSeconds < 0) "-" else "+") + h.toString().padStart(2, '0') + if (m != 0) m.toString().padStart(2, '0') else "" } else tz.ifEmpty { short }
    }

    // ---- reading ---------------------------------------------------------------------------------------------------------------------

    /** What a template filled in; the rest stays unset. */
    class Fields { var year: Int? = null; var yearDigits = 4; var bc = false; var month: Int? = null; var day: Int? = null; var doy: Int? = null; var hour: Int? = null; var hour12 = false; var pm: Boolean? = null
        var minute = 0; var second = 0; var micros = 0; var secondsOfDay: Int? = null; var offsetSeconds: Int? = null; var century: Int? = null; var julian: Int? = null }

    private fun bad(value: String, kw: String): Nothing = throw PgException(SqlState.INVALID_DATETIME_FORMAT, "invalid value \"$value\" for \"$kw\"")
    private fun range(what: String): Nothing = throw PgException(SqlState.DATETIME_FIELD_OVERFLOW, "date/time field value out of range: $what")

    fun parse(input: String, fmt: String): Fields {
        val f = Fields(); var pos = 0
        var checkAdjacent = false                                              // set for the field being read: nothing but a separator or the end may follow it
        fun skipSpaces() { while (pos < input.length && input[pos].isWhitespace()) pos++ }
        fun digits(max: Int, kw: String): Int {
            skipSpaces()
            var neg = false
            if (pos < input.length && (input[pos] == '-' || input[pos] == '+') && (kw == "TZH")) { neg = input[pos] == '-'; pos++ }
            val s = pos; while (pos < input.length && pos - s < max && input[pos].isDigit()) pos++
            if (pos == s) bad(input.substring(minOf(s, input.length)).take(10), kw)
            // a field that stopped at its width with another digit right behind it: the input does not fit the template (FF fields take what they need and leave the rest)
            if (checkAdjacent && pos - s == max && pos < input.length && input[pos].isDigit() && !kw.startsWith("FF")) throw PgException(SqlState.DATETIME_FIELD_OVERFLOW, "date/time field value out of range: \"$input\"")
            return input.substring(s, pos).toInt().let { if (neg) -it else it }
        }
        fun word(options: List<String>, kw: String): Int {
            skipSpaces()
            for ((i, o) in options.withIndex()) if (input.regionMatches(pos, o, 0, o.length, ignoreCase = true)) { pos += o.length; return i }
            bad(input.substring(minOf(pos, input.length)).take(10), kw)
        }
        val tokens = tokenize(fmt)
        for ((ti, t) in tokens.withIndex()) {
            val tight = tokens.getOrNull(ti + 1)?.kw != null            // another field follows directly: this one has its fixed width
            if (t.kw == null) {
                if (t.raw.length == 1 && !t.raw[0].isLetterOrDigit()) { if (t.raw[0].isWhitespace()) skipSpaces() else if (pos < input.length && !input[pos].isLetterOrDigit()) pos++ else if (pos < input.length && input[pos].isWhitespace()) pos++ }
                else { if (input.regionMatches(pos, t.raw, 0, t.raw.length, ignoreCase = true)) pos += t.raw.length else pos = minOf(input.length, pos + t.raw.length) }
                continue
            }
            checkAdjacent = !tight
            if (pos >= input.length) continue                                   // the input ended before the template did: the remaining fields keep their defaults
            val kw = t.kw.uppercase()
            when (kw) {
                "YYYY" -> { skipSpaces(); val st = pos; f.year = digits(if (tight) 4 else 7, kw); f.yearDigits = pos - st }
                "Y,YYY" -> { val a = digits(1, kw); if (pos < input.length && input[pos] == ',') pos++; f.year = a * 1000 + digits(3, kw); f.yearDigits = 4 }
                "YYY" -> { val st = pos; f.year = digits(3, kw); f.yearDigits = pos - st }
                "YY" -> { val v = digits(2, kw); f.year = v; f.yearDigits = 2 }
                "Y" -> { f.year = digits(1, kw); f.yearDigits = 1 }
                "MM" -> f.month = digits(2, kw)
                "MONTH" -> f.month = word(MONTHS, kw) + 1
                "MON" -> f.month = word(MONTHS.map { it.take(3) }, kw) + 1
                "DD" -> f.day = digits(2, kw); "DDD" -> f.doy = digits(3, kw)
                "DAY" -> word(DAYS, kw); "DY" -> word(DAYS.map { it.take(3) }, kw)
                "D", "ID" -> digits(1, kw)
                "HH", "HH12" -> { f.hour = digits(2, kw); f.hour12 = true }
                "HH24" -> f.hour = digits(2, kw)
                "MI" -> f.minute = digits(2, kw); "SS" -> f.second = digits(2, kw)
                "MS" -> { val s = pos; val v = digits(3, kw); f.micros = v * Math.pow(10.0, (3 - (pos - s)).toDouble()).toInt() * 1000 }
                "US" -> { val s = pos; val v = digits(6, kw); f.micros = v * Math.pow(10.0, (6 - (pos - s)).toDouble()).toInt() }
                "FF1", "FF2", "FF3", "FF4", "FF5", "FF6" -> { val n = kw.last() - '0'; val s = pos; val v = digits(n, kw); f.micros = v * Math.pow(10.0, (6 - (pos - s)).toDouble()).toInt() }
                "SSSS", "SSSSS" -> f.secondsOfDay = digits(5, kw)
                "AM", "PM", "A.M.", "P.M." -> { skipSpaces(); val isAm = input.regionMatches(pos, "am", 0, 2, true) || input.regionMatches(pos, "a.m.", 0, 4, true); val isPm = input.regionMatches(pos, "pm", 0, 2, true) || input.regionMatches(pos, "p.m.", 0, 4, true)
                    if (!isAm && !isPm) bad(input.substring(minOf(pos, input.length)).take(10), kw); f.pm = isPm; pos += if (input.regionMatches(pos, "a.m.", 0, 4, true) || input.regionMatches(pos, "p.m.", 0, 4, true)) 4 else 2 }
                "BC", "B.C." -> { if (input.regionMatches(pos, "bc", 0, 2, true)) { f.bc = true; pos += 2 } else if (input.regionMatches(pos, "b.c.", 0, 4, true)) { f.bc = true; pos += 4 } else if (input.regionMatches(pos, "ad", 0, 2, true)) pos += 2 else if (input.regionMatches(pos, "a.d.", 0, 4, true)) pos += 4 }
                "AD", "A.D." -> { if (input.regionMatches(pos, "bc", 0, 2, true)) { f.bc = true; pos += 2 } else if (input.regionMatches(pos, "ad", 0, 2, true)) pos += 2 }
                "CC" -> f.century = digits(2, kw); "J" -> f.julian = digits(7, kw)
                "TZ", "OF" -> {
                    if (!PostgresVersion.default.isAtLeast17) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "formatting field \"$kw\" is only supported in to_char")
                    // 17 parses both: OF as [+-]hh[:mm], TZ as an offset or UTC/GMT/Z; other zone names stay unsupported (loudly)
                    skipSpaces()
                    val s = pos
                    val sign = if (pos < input.length && (input[pos] == '+' || input[pos] == '-')) { pos++; if (input[pos - 1] == '-') -1 else 1 } else if (kw == "OF") bad(input.substring(minOf(pos, input.length)).take(10), kw) else 0
                    if (sign != 0 || kw == "OF") {
                        val hs = pos; while (pos < input.length && pos - hs < 2 && input[pos].isDigit()) pos++
                        if (pos == hs) bad(input.substring(minOf(s, input.length)).take(10), kw)
                        val h = input.substring(hs, pos).toInt(); var m = 0
                        if (pos < input.length && input[pos] == ':') { pos++; val ms = pos; while (pos < input.length && pos - ms < 2 && input[pos].isDigit()) pos++; m = input.substring(ms, pos).toIntOrNull() ?: bad(input.substring(minOf(s, input.length)).take(10), kw) }
                        f.offsetSeconds = sign * (h * 3600 + m * 60)
                    } else {
                        while (pos < input.length && input[pos].isLetter()) pos++
                        when (input.substring(s, pos).uppercase()) { "UTC", "GMT", "Z", "UT" -> f.offsetSeconds = 0; else -> throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "time zone \"${input.substring(s, pos)}\" in to_timestamp is not supported yet") }
                    }
                }
                "TZH" -> f.offsetSeconds = digits(2, kw) * 3600                       // digits() reads the sign
                "TZM" -> f.offsetSeconds = (f.offsetSeconds ?: 0) + digits(2, kw) * 60 * (if ((f.offsetSeconds ?: 0) < 0) -1 else 1)
                else -> bad(input.substring(minOf(pos, input.length)).take(10), kw)
            }
        }
        return f
    }

    /** The local date and time a parsed template describes, with the defaults Postgres uses for what was left out (year 1, January, the 1st, midnight). */
    fun toLocal(f: Fields): LocalDateTime {
        var year = f.year
        if (year != null && f.yearDigits == 2) year = if (year < 70) 2000 + year else 1900 + year
        if (f.century != null && year == null) year = (f.century!! - 1) * 100 + 1
        var date: LocalDate
        if (f.julian != null) date = LocalDate.ofEpochDay(f.julian!! - 2440588L)
        else {
            val y = if (f.bc) 1 - (year ?: 0) else (year ?: 0)                    // an unset year is year 0, which is 1 BC
            date = try {
                if (f.doy != null) LocalDate.ofYearDay(y, f.doy!!)
                else { val m = f.month?.takeIf { it != 0 } ?: 1; val d = f.day?.takeIf { it != 0 } ?: 1; if (m !in 1..12 || d < 1) range("month $m day $d"); if (d > YearMonth.of(y, m).lengthOfMonth()) range("day $d of month $m"); LocalDate.of(y, m, d) }
            } catch (e: DateTimeException) { range(e.message ?: "date") }
        }
        var hour = f.hour ?: 0
        if (f.hour12 || f.pm != null) {
            if (hour !in 1..12) throw PgException(SqlState.INVALID_DATETIME_FORMAT, "hour \"$hour\" is invalid for the 12-hour clock")
            if (f.pm == true && hour < 12) hour += 12 else if (f.pm == false && hour == 12) hour = 0
        }
        val time = if (f.secondsOfDay != null) LocalTime.ofSecondOfDay(f.secondsOfDay!!.toLong().coerceIn(0, 86399)).plusNanos(f.micros * 1000L)
            else { if (hour !in 0..24 || f.minute !in 0..59 || f.second !in 0..59) range("time $hour:${f.minute}:${f.second}"); LocalTime.of(hour % 24, f.minute, f.second, f.micros * 1000) }
        return LocalDateTime.of(date, time).let { if (hour == 24) it.plusDays(1) else it }
    }
}
