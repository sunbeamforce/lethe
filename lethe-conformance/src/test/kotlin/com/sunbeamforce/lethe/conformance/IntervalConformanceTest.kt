// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.conformance

import com.sunbeamforce.lethe.engine.types.Interval
import org.junit.jupiter.api.Test
import java.util.Random

class IntervalConformanceTest {
    private val edge = listOf("1 day", "2 days", "1 year", "1 year 2 months 3 days 04:05:06", "1 yr 2 mons", "3 weeks", "1 week 1 day", "04:05:06", "4:05", "-04:05:06", "04:05:06.789", "04:05:06.7890123", "100:00:00", "1 day 2 hours", "2 hours 30 minutes", "30 min", "45 s", "1.5 hours", "1.5 days", "1.5 months", "1.5 years", "0.5 week", "1 decade", "1 century", "1 millennium", "2 decades 3 years",
        "-1 day", "-1 year +2 months", "1 year -2 months", "-1 year -2 months -3 days -04:05:06", "1 day ago", "1 year 2 days ago", "-1 day ago", "ago", "5", "-5", "1.5", "5 5", "1 day 5", "0", "0 days", "00:00:00", "1 microsecond", "1500 ms", "1 msec", "1 usec", "123456789 us",
        "P1Y2M3DT4H5M6S", "P1D", "PT1H", "P1W", "P1.5Y", "PT0.5S", "P", "PT", "P1Y2", "p1d", "P0001-02-03T04:05:06", "1 year 2 months 3 days 4 hours 5 minutes 6 seconds", "1 YEAR", "  1 day  ", "+1 day", "1 days 2 days", "2147483647 months", "2147483648 months", "178000000 years", "2147483647 days", "2147483648 days", "9223372036854775807 us", "9223372036854775808 us", "2562047788 hours", "2562047789 hours",
        "infinity", "-infinity", "@ 1 day", "1 fortnight", "1 foo", "foo", "", " ", "1 day 12:00:00 ago", "12:60:00", "12:00:60", "1:2:3", "-1:30", "+1:30", "1 mon", "1 mons", "1 month", "11 months", "12 months", "13 months", "25 months", "-13 months", "36 hours", "-36 hours", "25 hours 61 minutes 61 seconds", "0.000001 seconds", "0.0000004 seconds", "0.0000005 seconds", "0.0000015 seconds")

    private fun randoms(seed: Long, n: Int): List<String> {
        val r = Random(seed); val units = listOf("year", "years", "mon", "months", "week", "day", "days", "hour", "hours", "min", "minutes", "sec", "seconds", "ms", "us")
        return List(n) {
            val k = 1 + r.nextInt(4)
            val s = (0 until k).joinToString(" ") { (if (r.nextInt(3) == 0) "-" else "") + r.nextInt(r.nextInt(3).let { if (it == 0) 5 else if (it == 1) 100 else 100000 }) + (if (r.nextInt(5) == 0) "." + r.nextInt(100) else "") + " " + units[r.nextInt(units.size)] }
            when (r.nextInt(5)) { 0 -> s + " ago"; 1 -> s + " " + "%d:%02d:%02d".format(r.nextInt(200) - 50, r.nextInt(60), r.nextInt(60)); else -> s }
        }
    }

    @Test fun interval() {
        val cmp = Comparison("interval")
        (edge + randoms(51, 4000)).distinct().forEach { cmp.check(it, TypeOracle.run("interval", "interval_send", it), TypeOracle.ours(Interval, it)) }
        cmp.assertNoDifferences()
    }
}
