// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

import java.nio.ByteBuffer
import java.time.Instant

/** A `time with time zone` value: the wall-clock time of day in microseconds, and the zone offset in seconds east of UTC. */
internal class PgTimeTz(val micros: Long, val offset: Int) : Comparable<PgTimeTz> {
    private fun utc() = micros - offset * 1_000_000L
    override fun equals(other: Any?) = other is PgTimeTz && micros == other.micros && offset == other.offset
    override fun hashCode() = (micros * 31 + offset).hashCode()
    /** `timetz_cmp`: by the instant in UTC, then (so equal instants have an order) the smaller offset east first. */
    override fun compareTo(other: PgTimeTz): Int {
        val c = utc().compareTo(other.utc())
        return if (c != 0) c else other.offset.compareTo(offset)
    }
}

internal object TimeTz : PgType(1266, "time with time zone", 12) {
    private val abbreviations = mapOf("utc" to 0, "gmt" to 0, "z" to 0, "pst" to -8, "pdt" to -7, "mst" to -7, "mdt" to -6, "cst" to -6, "cdt" to -5, "est" to -5, "edt" to -4, "cet" to 1, "cest" to 2, "eet" to 2, "eest" to 3, "bst" to 1, "jst" to 9)
    private val zoneSuffix = Regex("\\s*(?:([+-]\\d{1,2}(?::?\\d{2}(?::?\\d{2})?)?)|([A-Za-z][A-Za-z/_]*))$")

    /** [s] without a trailing numeric zone (`12:00:00+02` becomes `12:00:00`), for the plain `time` input, which ignores it. */
    public fun stripNumericZone(s: String): String { val m = Regex("(?<=\\d)\\s*[+-]\\d{1,2}(?::?\\d{2}(?::?\\d{2})?)?$").find(s); return if (m != null && s.indexOf(':') in 0 until m.range.first) s.substring(0, m.range.first) else s }

    /** The offset of the session's zone now, in seconds east. */
    public fun sessionOffset(session: Session): Int = session.timeZone.rules.getOffset(Instant.now()).totalSeconds

    override fun parse(input: String, session: Session): Any {
        val s = Temporal.trim(input)
        if (s.equals("allballs", ignoreCase = true)) return PgTimeTz(0, 0)
        if (s.equals("now", ignoreCase = true)) return PgTimeTz(Math.floorMod(SpecialTimes.local("now", session)!!, Temporal.USECS_PER_DAY), sessionOffset(session))
        val m = zoneSuffix.find(s)
        var timeText = s; var offset: Int? = null
        if (m != null && m.range.first > 0) {
            val z = m.groupValues[1].ifEmpty { m.groupValues[2] }
            timeText = s.substring(0, m.range.first)
            offset = if (m.groupValues[1].isNotEmpty()) {
                val sign = if (z[0] == '-') -1 else 1
                val digits = z.substring(1).split(':')
                val parts = if (digits.size == 1 && digits[0].length > 2) listOf(digits[0].substring(0, digits[0].length - 2), digits[0].takeLast(2)) else digits
                val h = parts[0].toInt(); val mi = parts.getOrNull(1)?.toInt() ?: 0; val sec = parts.getOrNull(2)?.toInt() ?: 0
                if (h > 15 || mi > 59 || sec > 59) throw PgException(SqlState.INVALID_TIME_ZONE_DISPLACEMENT_VALUE, "time zone displacement out of range: \"$input\"")
                sign * (h * 3600 + mi * 60 + sec)
            } else abbreviations[z.lowercase()]?.times(3600) ?: ZoneParsing.parse(z, "time with time zone", input).rules.getOffset(Instant.now()).totalSeconds
        }
        val micros = Temporal.parseTime(timeText.trim(), "time with time zone", input)
        return PgTimeTz(micros, offset ?: sessionOffset(session))
    }

    public fun formatOffset(offset: Int): String {
        val a = Math.abs(offset); val h = a / 3600; val mi = (a % 3600) / 60; val sec = a % 60
        return (if (offset < 0) "-" else "+") + "%02d".format(h) + (if (mi != 0 || sec != 0) ":%02d".format(mi) else "") + (if (sec != 0) ":%02d".format(sec) else "")
    }

    override fun format(value: Any, session: Session): String = (value as PgTimeTz).let { Temporal.formatTime(it.micros) + formatOffset(it.offset) }
    override fun encode(value: Any): ByteArray = (value as PgTimeTz).let { ByteBuffer.allocate(12).putLong(it.micros).putInt(-it.offset).array() }
    override fun decode(bytes: ByteArray): Any = ByteBuffer.wrap(bytes).let { PgTimeTz(it.long, -it.int) }
}
