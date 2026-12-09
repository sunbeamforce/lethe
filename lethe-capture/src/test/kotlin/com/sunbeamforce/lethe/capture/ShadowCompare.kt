// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.capture

import com.sunbeamforce.lethe.server.RecordedStatement
import java.sql.Types

/** How a recorded statement is replayed on real PostgreSQL and how the two outcomes are compared (shared by the scenario shadow run and the replay of recorded application runs). */
internal object ShadowCompare {
    /** Statements whose result legitimately differs between two servers (identity of the server, clocks, counters); compared by SQLSTATE class only. */
    val volatile = listOf(Regex("(?i)\\bnow\\(\\)|current_timestamp|clock_timestamp|statement_timestamp|transaction_timestamp|pg_try_advisory|version\\(\\)|current_database|pg_database|installed_on|current_catalog|current_user|pg_catalog\\.pg_type t JOIN|FROM  pg_type|typinput|pg_stat|txid_|pg_backend_pid|pg_postmaster"))

    /** OIDs of the built-in types a client binds, by name (the rest is sent untyped, as before). */
    private val typeNames = mapOf(16 to "bool", 17 to "bytea", 20 to "int8", 21 to "int2", 23 to "int4", 25 to "text", 26 to "oid", 114 to "json", 700 to "float4", 701 to "float8",
        1043 to "varchar", 1082 to "date", 1083 to "time", 1114 to "timestamp", 1184 to "timestamptz", 1186 to "interval", 1700 to "numeric", 2950 to "uuid", 3802 to "jsonb",
        1007 to "_int4", 1009 to "_text", 1016 to "_int8", 1015 to "_varchar", 199 to "_json", 3807 to "_jsonb", 2951 to "_uuid")

    fun replay(oracleConn: java.sql.Connection, s: RecordedStatement): RecordedStatement {
        return try {
            // pgjdbc wants `?` markers; the recorded SQL has the server-side `$n` form, so rewrite it and expand the parameter list in order of use
            if (s.params.isEmpty()) return oracleConn.createStatement().use { st ->          // no parameters: send the text as it is (a `?` or `$` inside a literal must not be read as a marker)
                if (st.execute(s.sql)) st.resultSet.use { rs -> val n = rs.metaData.columnCount; val rows = ArrayList<List<String?>>(); while (rs.next()) rows += (1..n).map { rs.getString(it) }
                    s.copy(rows = rows, tag = null, sqlState = null) }
                else s.copy(rows = null, tag = "count ${st.updateCount}", sqlState = null)
            }
            val ordered = ArrayList<String?>()
            val sql = Regex("\\$(\\d+)").replace(s.sql) { m -> ordered += s.params[m.groupValues[1].toInt() - 1]; "?" }
            oracleConn.prepareStatement(sql).use { ps ->
                // the recording keeps the parameter type OIDs the client declared or the server inferred: bind with them, so the oracle sees the same typed statement
                val oids = ArrayList<Int?>(); Regex("\\$(\\d+)").findAll(s.sql).forEach { m -> oids += s.paramTypes.getOrNull(m.groupValues[1].toInt() - 1) }
                ordered.forEachIndexed { i, v ->
                    val typeName = oids.getOrNull(i)?.let { typeNames[it] }
                    when {
                        v == null -> ps.setNull(i + 1, Types.NULL)
                        typeName != null -> ps.setObject(i + 1, org.postgresql.util.PGobject().also { o -> o.type = typeName; o.value = v })
                        else -> ps.setObject(i + 1, v, Types.OTHER)
                    }
                }
                if (ps.execute()) ps.resultSet.use { rs -> val n = rs.metaData.columnCount; val rows = ArrayList<List<String?>>(); while (rs.next()) rows += (1..n).map { rs.getString(it) }
                    s.copy(rows = rows, tag = null, sqlState = null) }
                else s.copy(rows = null, tag = "count ${ps.updateCount}", sqlState = null)
            }
        } catch (e: IndexOutOfBoundsException) { s.copy(rows = null, tag = null, sqlState = "REPLAY") } catch (e: java.sql.SQLException) { if (System.getProperty("lethe.shadow.verbose") != null) println("SHADOWERR ${s.sql.take(80)} ${s.params} -> ${e.sqlState} ${e.message?.lineSequence()?.first()}"); s.copy(rows = null, tag = null, sqlState = e.sqlState ?: "?") }
    }

    fun comparable(s: RecordedStatement): String {
        val state = s.sqlState; val rows = s.rows
        return when {
            state != null -> "error ${state.take(2)}"
            rows != null -> "rows " + rows.map { it.joinToString("|") { c -> (c ?: "<null>").replace(Regex("bench_\\d+_\\d+|^lethe$|hibernate_orm_test_\\d+"), "<db>").replace(Regex("^(-?\\d+)\\.0$"), "$1") } }.sorted()
            else -> "ok"
        }
    }

    fun coarse(s: RecordedStatement): String = s.sqlState?.let { "error ${it.take(2)}" } ?: "ok"
}
