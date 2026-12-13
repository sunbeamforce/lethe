// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.server

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException

/**
 * No statement may end a connection (plan M10, workstream W11). Each case is a statement from PostgreSQL's own regression suite that used to kill Lethe's connection
 * thread with a StackOverflowError or an OutOfMemoryError; PostgreSQL raises a named error and the session goes on, and so must Lethe: the right SQLSTATE, and the same
 * connection answers the next statement.
 */
class CrashSafetyTest {
    private fun connect(s: LetheServer): Connection = DriverManager.getConnection(s.jdbcUrl, "u", "p")

    private fun failsWith(c: Connection, state: String, sql: String) {
        val e = try { c.createStatement().use { it.execute(sql) }; null } catch (e: SQLException) { e }
        assertEquals(state, e?.sqlState, "SQLSTATE of: ${sql.take(80)} (${e?.message?.lines()?.first()})")
        c.createStatement().use { st -> st.executeQuery("select 42").use { rs -> rs.next(); assertEquals(42, rs.getInt(1), "the connection must answer after: ${sql.take(60)}") } }
    }

    @Test fun infiniteRecursionIsAStackDepthError() = LetheServer().use { s -> connect(s).use { c ->
        c.createStatement().use { it.execute("create function infinite_recurse() returns int as 'select infinite_recurse()' language sql") }
        failsWith(c, "54001", "select infinite_recurse()")
    } }

    @Test fun deeplyNestedJsonIsAStackDepthError() = LetheServer().use { s -> connect(s).use { c ->
        c.createStatement().use { it.execute("set max_stack_depth = '100kB'") }
        failsWith(c, "54001", "select repeat('[', 10000)::json")
        failsWith(c, "54001", "select repeat('[', 10000)::jsonb")
        failsWith(c, "54001", "select repeat('{\"a\":', 10000)::jsonb")
    } }

    @Test fun hugeArraySubscriptIsAProgramLimitError() = LetheServer().use { s -> connect(s).use { c ->
        c.createStatement().use { it.execute("create table arr_pk_tbl (pk int4 primary key, f1 int[])") }
        c.createStatement().use { it.execute("insert into arr_pk_tbl values (10, '[-2147483648:-2147483647]={1,2}')") }
        failsWith(c, "54000", "update arr_pk_tbl set f1[2147483647] = 42 where pk = 10")
    } }

    @Test fun anEndlessSeriesWithALimitDoesNotKillTheConnection() = LetheServer().use { s -> connect(s).use { c ->
        // PostgreSQL returns the first rows; Lethe must at least not lose the connection (an error or the rows, never a dead connection)
        val ok = try { c.createStatement().use { st -> st.executeQuery("select generate_series('2022-01-01 00:00'::timestamp, 'infinity'::timestamp, '1 month'::interval) limit 10").use { rs -> var n = 0; while (rs.next()) n++; n == 10 } } }
                 catch (e: SQLException) { e.sqlState == "53200" || e.sqlState == "54000" }
        assertTrue(ok)
        c.createStatement().use { st -> st.executeQuery("select 42").use { rs -> rs.next(); assertEquals(42, rs.getInt(1)) } }
    } }
}

class CopyOfDmlTest {
    @Test fun copyOfInsertReturningWritesTheRows() = LetheServer().use { s ->
        DriverManager.getConnection(s.jdbcUrl, "u", "p").use { c ->
            c.createStatement().use { it.execute("create table copydml_test (id serial, t text)") }
            val out = java.io.StringWriter()
            val mgr = org.postgresql.copy.CopyManager(c.unwrap(org.postgresql.core.BaseConnection::class.java))
            assertEquals(1L, mgr.copyOut("copy (insert into copydml_test (t) values ('f') returning id, t) to stdout", out))
            assertEquals("1\tf\n", out.toString())
            val e = try { mgr.copyOut("copy (insert into copydml_test (t) values ('g')) to stdout", java.io.StringWriter()); null } catch (e: SQLException) { e }
            assertEquals("0A000", e?.sqlState)
            c.createStatement().use { st -> st.executeQuery("select count(*) from copydml_test").use { rs -> rs.next(); assertEquals(1, rs.getInt(1)) } }
        }
    }
}

class DropColumnPartitionKeyTest {
    @Test fun droppingAnEarlierColumnKeepsThePartitionKeyRight() = LetheServer().use { s ->
        DriverManager.getConnection(s.jdbcUrl, "u", "p").use { c ->
            c.createStatement().use { st ->
                st.execute("create table p (b int, junk int, a int) partition by range (a, b)")
                st.execute("alter table p drop column junk")
                st.execute("create table p1 (b int, a int)")
                st.execute("alter table p attach partition p1 for values from (0,0) to (10,10)")
                st.execute("insert into p values (1, 2)")
                st.executeQuery("select count(*) from p1").use { rs -> rs.next(); assertEquals(1, rs.getInt(1)) }
                val e = try { st.execute("alter table p drop column a"); null } catch (e: SQLException) { e }
                assertEquals("42P16", e?.sqlState)
            }
        }
    }
}

class SetOfTableFunctionTest {
    private fun rows(c: Connection, sql: String): List<String> =
        c.createStatement().use { st -> st.executeQuery(sql).use { rs -> buildList { while (rs.next()) add("${rs.getInt(1)}:${rs.getString(2)}") } } }

    @Test fun returnsSetofTableAnswersSelectStar() = LetheServer().use { s -> DriverManager.getConnection(s.jdbcUrl, "u", "p").use { c ->
        c.createStatement().use { st ->
            st.execute("create table t1 (a int, b text)")
            st.execute("insert into t1 values (1,'x'),(2,'y')")
            st.execute("create function viaLoop() returns setof t1 as 'DECLARE rec RECORD; BEGIN FOR rec IN select * from t1 order by a LOOP RETURN NEXT rec; END LOOP; RETURN; END;' language plpgsql")
            st.execute("create function viaQuery() returns setof t1 as 'BEGIN RETURN QUERY select * from t1 order by a; END;' language plpgsql")
            st.execute("create function viaRow() returns setof t1 as \$\$\ndeclare r t1;\nbegin\n  r.a := 7; r.b := 'z';\n  return next r;\nend \$\$ language plpgsql")
        }
        assertEquals(listOf("1:x", "2:y"), rows(c, "select * from viaLoop()"))
        assertEquals(listOf("1:x", "2:y"), rows(c, "select * from viaQuery()"))
        assertEquals(listOf("7:z"), rows(c, "select * from viaRow()"))
        assertEquals(listOf("2:y"), rows(c, "select * from viaLoop() where a = 2"))
    } }
}
