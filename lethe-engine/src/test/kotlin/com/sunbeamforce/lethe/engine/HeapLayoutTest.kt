// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.storage.HeapLayout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** The numbers come from PostgreSQL 16.16 (docs/compat/m7-oracle-facts.md and probe 470): 226 rows of (int, int) per page, then (4,97) for the 97th row of the fifth page... */
class HeapLayoutTest {
    @Test fun twoIntRowsFill226PerPage() {
        val h = HeapLayout()
        val places = (1..1000).map { h.place(24 + 8) }
        assertEquals(0 to 1, places[0]); assertEquals(0 to 226, places[225]); assertEquals(1 to 1, places[226]); assertEquals(4 to 96, places[999])
        assertEquals(5, h.pageCount)
    }

    @Test fun anUpdateStaysOnItsPageAndVacuumGivesSpaceBack() {
        val h = HeapLayout()
        repeat(1000) { h.place(32) }
        assertEquals(4 to 97, h.place(32, nearPage = 4))          // the new version of a row of the last page
        for (i in 2..100) h.kill(0, i)
        assertEquals(4 to 98, h.place(32))                          // dead space is not reused before vacuum
        h.vacuum()
        assertEquals(0 to 2, h.place(32))                           // the first freed slot of the first page with room
    }
}

class TupleSizerTest {
    private fun col(n: String, t: com.sunbeamforce.lethe.engine.types.PgType) = Column(n, t, false, null)

    /** Probe 470: `(id serial, t text, n numeric, d date, ts timestamptz, flag bool)` with 500 rows `'row N'`, N, date, now(), bool put 120 rows on each page. */
    @Test fun aMixedRowFits120PerPage() {
        val cols = listOf(col("id", com.sunbeamforce.lethe.engine.types.Int4), col("t", com.sunbeamforce.lethe.engine.types.Text), col("n", com.sunbeamforce.lethe.engine.types.NumericType()),
            col("d", com.sunbeamforce.lethe.engine.types.Date), col("ts", com.sunbeamforce.lethe.engine.types.Timestamptz), col("flag", com.sunbeamforce.lethe.engine.types.Bool))
        val h = com.sunbeamforce.lethe.engine.storage.HeapLayout()
        val places = (1..500).map { g -> val vals = arrayOf<Any?>(g, "row $g", com.sunbeamforce.lethe.engine.types.PgNumeric.Finite(java.math.BigDecimal(g)), 7000L + g, 1_000_000L, g % 2 == 0); h.place(TupleSizer.size(cols, vals)) }
        assertEquals(0 to 120, places[119]); assertEquals(1 to 1, places[120]); assertEquals(5, h.pageCount); assertEquals(4 to 20, places[499])
    }
}
