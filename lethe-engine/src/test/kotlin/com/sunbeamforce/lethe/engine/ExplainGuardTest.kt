// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.PgException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ExplainGuardTest {
    private fun rows(s: EngineSession, sql: String) = (s.execute(sql).single() as Result.Rows).rows
    private fun plan(s: EngineSession, sql: String) = rows(s, sql).map { it[0].toString() }
    private fun session(): EngineSession {
        val s = Engine().connect()
        s.execute("create table ja (id int primary key, g int, v int, pad text)")
        s.execute("insert into ja select g, g % 50, g, repeat('x', 40) from generate_series(1, 2000) g")
        s.execute("create index ja_g on ja (g)"); s.execute("analyze ja")
        return s
    }

    @Test fun constructsThatCannotBePrintedExactlyAreRefusedByName() {
        val s = session()
        for ((sql, what) in listOf(
            "explain select * from ja where id = any (array[1,2,3])" to "ANY or ALL",
            "explain select * from ja where case when v > 5 then true else false end" to "CASE",
            "explain select * from ja where id in (select id from ja)" to "sub-select",
            "explain select * from ja where (v, g) = (5, 5)" to "comparison",
            "explain select * from ja where id = 5 for update" to "FOR UPDATE",
            "explain select * from ja offset 5" to "OFFSET",
            "explain select * from ja where extract(year from now()) = 2026" to "comparison",
            "explain select * from ja where id = 1 or not (v > 5 and g = 3)" to "NOT",
            "explain select * from ja a left join ja b on a.id = b.id" to "join",
            "explain (format json) select * from ja" to "FORMAT json",
            "explain (verbose) select * from ja" to "verbose",
            "explain update ja set v = 1 from ja b where ja.id = b.id" to "UPDATE ... FROM",
            "explain delete from ja using ja b where ja.id = b.id" to "DELETE ... USING",
            "explain select * from ja tablesample system (10)" to "TABLESAMPLE",
        )) {
            val e = assertThrows(PgException::class.java) { s.execute(sql) }
            assertEquals("0A000", e.sqlState, sql)
            assertTrue(e.message!!.contains(what, ignoreCase = true), "$sql: ${e.message}")
        }
    }

    @Test fun aTableTheServerWouldSampleIsRefused() {
        val s = session()
        s.execute("create table big (k int, v int)")
        s.execute("insert into big select g % 977, g from generate_series(1, 31000) g")
        s.execute("analyze big")
        val refused = assertThrows(PgException::class.java) { s.execute("explain select * from big where k = 5") }
        assertEquals("0A000", refused.sqlState)
        assertTrue(refused.message.orEmpty().contains("more than 30000 rows"))
        s.execute("delete from big where v > 30000"); s.execute("analyze big")
        assertTrue(plan(s, "explain select * from big where k = 5").first().startsWith("Seq Scan on big"))
    }

    @Test fun joinsArePrintedOnlyWhenSettled() {
        val s = session()
        s.execute("create table jb (id int primary key, ref int)"); s.execute("insert into jb select g, g % 300 from generate_series(1, 500) g"); s.execute("analyze jb")
        for (sql in listOf("explain select * from ja right join jb using (id)", "explain select * from ja where exists (select 1 from jb where jb.ref = ja.id)",
                "explain select * from ja, jb, ja a2 where ja.id = jb.ref and jb.id = a2.id")) {
            val e = assertThrows(PgException::class.java) { s.execute(sql) }
            assertEquals("0A000", e.sqlState, sql)
        }
        for (sql in listOf("explain select * from ja left join jb on ja.id = jb.ref and ja.v > 5", "explain select * from ja left join jb on ja.id = jb.ref where jb.id > 5",
                "explain select * from ja full join jb on ja.id = jb.ref", "explain select * from ja left join jb on ja.id = jb.ref left join ja a2 on a2.id = jb.id")) {
            val e = assertThrows(PgException::class.java) { s.execute(sql) }
            assertEquals("0A000", e.sqlState, sql)
        }
        // a left join to a unique key that nothing else uses is not executed: the plan is the scan of the preserved table
        assertEquals(plan(s, "explain (costs off) select ja.id from ja"), plan(s, "explain (costs off) select ja.id from ja left join ja a2 on ja.id = a2.id"))
        // an unambiguous inner join is printed
        assertTrue(plan(s, "explain (costs off) select * from ja join jb on ja.id = jb.ref where jb.id = 3").isNotEmpty())
    }

    @Test fun notOfAComparisonIsFoldedLikeTheServer() {
        val s = session()
        assertEquals(listOf("Seq Scan on ja", "  Filter: (v <= 5)"), plan(s, "explain (costs off) select * from ja where not (v > 5)"))
    }

    @Test fun explainAnalyzeRunsTheStatement() {
        val s = session()
        val out = plan(s, "explain (analyze, costs off, timing off, summary off) delete from ja where id <= 3")
        assertTrue(out.first().matches(Regex("Delete on ja \\(actual rows=0(\\.00)? loops=1\\).*")), out.toString())
        assertTrue(out.any { Regex("\\(actual rows=3(\\.00)? loops=1\\)").containsMatchIn(it) }, out.toString())
        assertEquals(1997L, rows(s, "select count(*) from ja")[0][0].toString().toLong(), "the rows are really gone")
    }

    @Test fun approximateModeKeepsTheOldBehaviourWithANotice() {
        val s = session()
        System.setProperty("lethe.explain", "approximate")
        try {
            val out = plan(s, "explain (costs off) select * from ja where case when v > 5 then true else false end")
            assertTrue(out.first().startsWith("Seq Scan on ja"), out.toString())
            assertTrue(s.drainNotices().any { it.message.contains("approximate") })
        } finally { System.clearProperty("lethe.explain") }
    }
}
