// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.conformance

import com.sunbeamforce.lethe.bench.Candidates
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.ResultSet

/** What pgjdbc does with cursors, on PostgreSQL 16 and on Lethe: a `refcursor` column read as a ResultSet, and a plain query streamed with a fetch size. */
class CursorJdbcDifferentialTest {
    private fun run(c: Connection): String {
        val out = StringBuilder()
        c.autoCommit = true
        c.createStatement().use { st ->
            st.execute("create table t (id int primary key, name text)")
            st.execute("insert into t select g, 'n' || g from generate_series(1, 25) g")
            st.execute("create function open_t() returns refcursor language plpgsql as 'declare rc refcursor; begin open rc for select id, name from t order by id; return rc; end'")
            st.execute("create function open_named(n refcursor) returns refcursor language plpgsql as 'begin open n for select id from t order by id desc; return n; end'")
        }
        c.autoCommit = false
        c.prepareStatement("select open_t()").use { ps ->
            ps.executeQuery().use { r0 -> r0.next(); (r0.getObject(1) as ResultSet).use { rs -> var n = 0; var sum = 0; while (rs.next()) { n++; sum += rs.getInt(1) }; out.append("refcursor rows=$n sum=$sum;") } }
        }
        c.prepareStatement("select open_named(cast(? as refcursor))").use { ps ->
            ps.setString(1, "dyn"); ps.executeQuery().use { it.next(); out.append("name=").append(it.getString(1)).append(';') }
        }
        c.createStatement().use { st -> st.executeQuery("fetch 3 from dyn").use { rs -> out.append("fetch:"); while (rs.next()) out.append(rs.getInt(1)).append(',') } }
        c.commit()
        c.createStatement().use { st -> st.fetchSize = 4; st.executeQuery("select id from t order by id").use { rs -> var n = 0; var last = 0; while (rs.next()) { n++; last = rs.getInt(1) }; out.append(";streamed=$n last=$last") } }
        c.commit()
        try { c.createStatement().use { st -> st.executeQuery("fetch 1 from dyn").close() } } catch (e: java.sql.SQLException) { out.append(";after commit ").append(e.sqlState) }
        c.rollback()
        return out.toString()
    }

    @Test fun cursorsThroughPgjdbc() {
        val results = listOf(System.getProperty("lethe.oracle", "zonky-c"), "lethe").map { id ->
            val cand = Candidates.byId(id).also { it.start() }
            val db = cand.createDatabase()
            try { db.connect().use { c -> try { run(c) } catch (e: Exception) { "harness error: $e" } } } finally { runCatching { db.close() } }
        }
        println("LETHECURSOR oracle=${results[0]}")
        println("LETHECURSOR lethe=${results[1]}")
        assertEquals(results[0], results[1])
    }
}
