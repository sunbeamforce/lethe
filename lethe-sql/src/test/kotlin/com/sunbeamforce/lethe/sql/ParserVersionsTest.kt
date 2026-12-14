// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.sql

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Every supported major has its own parser module (ADR 0026): it reports its own version, and syntax that only a newer major has fails on the older ones. */
class ParserVersionsTest {
    private fun json(sql: String, major: Int): String? = (PgQuery.parseJson(sql, major) as? ParseOutcome.Ok)?.value

    @Test fun eachModuleReportsItsOwnVersion() {
        for ((major, num) in listOf(16 to 160000, 17 to 170000, 18 to 180000, 19 to 190000)) {
            val v = Regex("\"version\":(\\d+)").find(json("select 1", major)!!)!!.groupValues[1].toInt()
            assertTrue(v in num..num + 99, "PostgreSQL $major parser reports version $v")
        }
    }

    @Test fun newSyntaxParsesOnlyWhereItExists() {
        // REPACK (and CLUSTER as a form of it) is new in 19; a virtual generated column is new in 18
        assertEquals(listOf(false, false, false, true), listOf(16, 17, 18, 19).map { json("repack t", it) != null })
        assertEquals(listOf(false, false, true, true), listOf(16, 17, 18, 19).map { json("create table t (a int, b int generated always as (a) virtual)", it) != null })
        assertTrue(json("repack t", 19)!!.contains("RepackStmt"))
    }

    @Test fun plpgsqlNamesTheVariableAReturnReturns() {
        val fn = "create function f() returns setof int as 'declare x int; begin x := 1; return next x; end' language plpgsql"
        for (major in listOf(16, 17, 18, 19)) {
            val outcome = PgQuery.parsePlpgsqlJson(fn, major)
            val tree = (outcome as? ParseOutcome.Ok)?.value ?: error("PostgreSQL $major: $outcome")
            assertTrue(Regex("\"PLpgSQL_stmt_return_next\":\\{[^}]*\"retvarno\":[1-9]").containsMatchIn(tree), "PostgreSQL $major: $tree".take(300))
        }
    }
}
