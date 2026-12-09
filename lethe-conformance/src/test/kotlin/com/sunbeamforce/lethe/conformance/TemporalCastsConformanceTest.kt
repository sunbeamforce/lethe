// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.conformance

import com.sunbeamforce.lethe.engine.types.Casts
import com.sunbeamforce.lethe.engine.types.Date
import com.sunbeamforce.lethe.engine.types.Interval
import com.sunbeamforce.lethe.engine.types.PgException
import com.sunbeamforce.lethe.engine.types.PgType
import com.sunbeamforce.lethe.engine.types.Session
import com.sunbeamforce.lethe.engine.types.Text
import com.sunbeamforce.lethe.engine.types.Time
import com.sunbeamforce.lethe.engine.types.Timestamp
import com.sunbeamforce.lethe.engine.types.Timestamptz
import org.junit.jupiter.api.Test
import java.time.ZoneId

class TemporalCastsConformanceTest {
    private class T(val sql: String, val type: PgType, val send: String)
    private val date = T("date", Date, "date_send"); private val time = T("time", Time, "time_send"); private val ts = T("timestamp", Timestamp, "timestamp_send")
    private val tstz = T("timestamptz", Timestamptz, "timestamptz_send"); private val iv = T("interval", Interval, "interval_send"); private val text = T("text", Text, "textsend")

    private val dates = listOf("2026-12-04", "1970-01-01", "2000-01-01", "0001-01-01", "0044-03-15 BC", "4713-01-01 BC", "294276-12-31", "294277-01-01", "5874897-12-31", "infinity", "-infinity", "2026-03-08", "2026-11-01", "2026-03-29", "2026-10-25")
    private val times = listOf("00:00", "12:34:56.789012", "23:59:59.999999", "24:00:00", "01:30:00", "02:30:00")
    private val timestamps = listOf("2026-12-04 12:34:56", "2026-03-08 02:30:00", "2026-03-08 03:30:00", "2026-11-01 01:30:00", "2026-03-29 01:30:00", "2026-10-25 01:30:00", "1970-01-01 00:00:00", "0044-03-15 12:00:00 BC", "294276-12-31 23:59:59", "infinity", "-infinity", "2026-12-04 00:00:00", "2026-12-04 23:59:59.999999", "1900-01-01 00:00:00")
    private val tstzs = timestamps.filter { !it.startsWith("294276") } + listOf("2026-12-04 12:34:56+06", "2026-12-04 23:30:00-05", "2026-12-04 00:00:00+00", "2026-12-04 18:30:00+00")
    private val intervals = listOf("1 day", "1 day 02:03:04", "-1 day", "25:00:00", "-25:00:00", "00:00:00", "13:14:15.161718", "-00:00:00.000001", "1 month", "1 year 2 mons 3 days 04:05:06", "100 hours", "-100 hours")

    private fun run(from: T, to: T, inputs: List<String>, zone: String) {
        val session = Session(ZoneId.of(zone))
        val cmp = Comparison("${from.sql} -> ${to.sql} (zone $zone)")
        inputs.distinct().forEach { input ->
            val expected = TypeOracle.cast(from.sql, to.sql, to.send, input, timeZone = zone)
            val actual = try {
                val v = Casts.cast(from.type.parse(input, session), from.type, to.type, session)
                if (v == null) TypeResult.Null else TypeResult.Ok(to.type.format(v, session), to.type.encode(v).joinToString("") { "%02x".format(it) })
            } catch (e: PgException) { TypeResult.Err(e.sqlState, e.message ?: "") }
            cmp.check(input, expected, actual)
        }
        cmp.assertNoDifferences()
    }

    private val zones = listOf("UTC", "Asia/Dhaka", "America/New_York", "Europe/London", "Australia/Lord_Howe")

    @Test fun matrix() {
        for (z in zones) {
            run(date, ts, dates, z); run(date, tstz, dates, z); run(ts, date, timestamps, z); run(tstz, date, tstzs, z)
            run(ts, tstz, timestamps, z); run(tstz, ts, tstzs, z); run(ts, time, timestamps, z); run(tstz, time, tstzs, z)
            run(time, iv, times, z); run(iv, time, intervals, z)
            for (f in listOf(date, time, ts, tstz, iv)) run(f, text, when (f) { date -> dates; time -> times; ts -> timestamps; tstz -> tstzs; else -> intervals }, z)
            run(text, tstz, tstzs, z); run(text, ts, timestamps, z); run(text, date, dates, z)
        }
    }
}
