// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.conformance

import com.sunbeamforce.lethe.engine.types.Date
import com.sunbeamforce.lethe.engine.types.PgType
import com.sunbeamforce.lethe.engine.types.Session
import com.sunbeamforce.lethe.engine.types.Time
import com.sunbeamforce.lethe.engine.types.Timestamp
import com.sunbeamforce.lethe.engine.types.Timestamptz
import org.junit.jupiter.api.Test
import java.time.ZoneId
import java.util.Random

class TemporalTypesConformanceTest {
    private fun run(label: String, type: PgType, sqlType: String, sendFn: String, inputs: List<String>, zone: String? = null) {
        val cmp = Comparison(label)
        val session = if (zone == null) Session.DEFAULT else Session(ZoneId.of(zone))
        inputs.distinct().forEach { cmp.check(it, TypeOracle.run(sqlType, sendFn, it, timeZone = zone ?: "UTC"), TypeOracle.ours(type, it, session)) }
        cmp.assertNoDifferences()
    }

    private val dates = listOf("2026-12-04", "2026-1-5", "0001-01-01", "0001-01-01 BC", "0044-03-15 BC", "4713-01-01 BC", "4714-12-31 BC", "5874897-12-31", "5874898-01-01", "294276-12-31", "10000-01-01", "2024-02-29", "2023-02-29", "1900-02-29", "2000-02-29",
        "2026-02-30", "2026-13-01", "2026-00-10", "2026-01-00", "2026-01-32", "0000-01-01", "  2026-12-04  ", "2026-12-04 AD", "2026-12-04 bc", "2020-01-01 +06", "2020-01-01 -05:30", "2020-01-01 UTC", "2020-01-01 Asia/Dhaka", "2020-01-01 +16", "2020-01-01 bogus", "2020-01-01 +06 BC", "0044-03-15 +06 BC", "infinity", "-infinity", "Infinity", "epoch", "1970-01-01", "1999-12-31", "2000-01-01", "2026-12-04x", "2026/12/04", "20261204", "12/04/2026", "December 4, 2026", "04-Dec-2026", "today",
        "", " ", "2026-12", "2026--12-04", "+2026-12-04", "-2026-12-04", "999-01-01", "99-01-01", "1-1-1")
    private val times = listOf("00:00", "00:00:00", "12:34:56", "12:34:56.7", "12:34:56.789012", "12:34:56.7890123", "12:34:56.7890125", "12:34:56.99999949", "12:34:56.9999995", "23:59:59.9999995", "23:59:60", "24:00:00", "24:00:01", "24:01", "25:00", "1:2:3", "01:02", "9:5", "12:60", "12:34:61",
        "allballs", " 12:00 ", "12:00:00.", "12:00:00.000000", "12:00 PM", "noon", "12", "1234", "12:34:56+06", "12:34:56 UTC", "", " ", "12:34:56:78", "-12:00", "12.5")
    private val timestamps = dates.take(3).flatMap { d -> listOf("$d 12:34:56", "${d}T12:34:56.789", "$d 00:00", "$d 24:00:00", "$d 23:59:59.9999999") } + listOf(
        "2026-12-04 12:34:56 BC", "2026-12-04 12:34:56+06", "2026-12-04 12:34:56 Asia/Dhaka", "2026-12-04 12:34:56Z", "2026-12-04T12:34:56.5-05:30", "infinity", "-infinity", "epoch", "1970-01-01 00:00:00", "2000-01-01 00:00:00", "294276-12-31 23:59:59", "294277-01-01 00:00:00", "4714-12-31 23:59:59 BC",
        "4713-01-01 00:00:00 BC", "2026-12-04", "12:34:56", "2026-12-04 25:00", "2026-02-30 10:00", "2026-12-04  12:34", "2026-12-04T12", "2026-12-04 12:34:56 PST", "2026-12-04 12:34:56 America/New_York", "", " ")
    private val tzSuffixes = listOf("", "Z", "z", "+06", "+06:00", "+0600", "-04", "-04:30", "+05:53:20", "+00", "+15:59", "+16", "UTC", " UTC", "GMT", "Asia/Dhaka", "asia/dhaka", "America/New_York", "Europe/London", "Australia/Lord_Howe", "Asia/Kolkata", "EST", "PST", "BST", "bogus/zone", "+7", "+6:30")
    private val tzBases = listOf("2026-12-04 12:34:56", "2026-07-04 12:34:56.789", "2026-03-08 02:30:00", "2026-03-08 03:30:00", "2026-11-01 01:30:00", "2026-03-29 01:30:00", "2026-10-25 01:30:00", "2026-10-04 02:15:00", "1900-01-01 00:00:00", "0044-03-15 12:00:00 BC", "1970-01-01 00:00:00", "9999-12-31 23:59:59")

    private fun randomDates(seed: Long, n: Int): List<String> { val r = Random(seed); return List(n) { val y = when (r.nextInt(5)) { 0 -> 1 + r.nextInt(300); 1 -> 1900 + r.nextInt(250); 2 -> 1000 + r.nextInt(9000); 3 -> 10000 + r.nextInt(300000); else -> 2000 + r.nextInt(60) }
        "%04d-%02d-%02d%s".format(y, 1 + r.nextInt(13), 1 + r.nextInt(32), if (r.nextInt(8) == 0) " BC" else "") } }
    private fun randomTimes(seed: Long, n: Int): List<String> { val r = Random(seed); return List(n) { "%d:%02d:%02d%s".format(r.nextInt(26), r.nextInt(62), r.nextInt(62), if (r.nextBoolean()) "." + (1..(1 + r.nextInt(8))).joinToString("") { r.nextInt(10).toString() } else "") } }

    @Test fun date() = run("date", Date, "date", "date_send", dates + randomDates(31, 3000))
    @Test fun time() = run("time", Time, "time", "time_send", times + randomTimes(32, 3000))
    @Test fun timestamp() = run("timestamp", Timestamp, "timestamp", "timestamp_send", timestamps + randomDates(33, 1500).map { it + " " + randomTimes(34, 1)[0] })

    private val zones = listOf("UTC", "Asia/Dhaka", "America/New_York", "Europe/London", "Australia/Lord_Howe", "Asia/Kolkata")
    private fun tzInputs() = tzBases.flatMap { b -> tzSuffixes.map { if (it.isEmpty() || it.startsWith(" ")) b + it else if (b.endsWith("BC")) b else "$b$it" } } + timestamps

    @Test fun timestamptz_utc() = run("timestamptz (session UTC)", Timestamptz, "timestamptz", "timestamptz_send", tzInputs())
    @Test fun timestamptz_dhaka() = run("timestamptz (session Asia/Dhaka)", Timestamptz, "timestamptz", "timestamptz_send", tzInputs(), "Asia/Dhaka")
    @Test fun timestamptz_new_york() = run("timestamptz (session America/New_York)", Timestamptz, "timestamptz", "timestamptz_send", tzInputs(), "America/New_York")
    @Test fun timestamptz_london() = run("timestamptz (session Europe/London)", Timestamptz, "timestamptz", "timestamptz_send", tzInputs(), "Europe/London")
    @Test fun timestamptz_lord_howe() = run("timestamptz (session Australia/Lord_Howe)", Timestamptz, "timestamptz", "timestamptz_send", tzInputs(), "Australia/Lord_Howe")
    @Test fun timestamptz_kolkata() = run("timestamptz (session Asia/Kolkata)", Timestamptz, "timestamptz", "timestamptz_send", tzInputs(), "Asia/Kolkata")
    @Test fun timestamptz_random_dates() = run("timestamptz random dates (session America/New_York)", Timestamptz, "timestamptz", "timestamptz_send", randomDates(35, 1500).filter { !it.endsWith("BC") }.map { it + " " + randomTimes(36, 1)[0] }, "America/New_York")
}
