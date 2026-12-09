// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.conformance

import com.sunbeamforce.lethe.bench.BenchDatabase
import com.sunbeamforce.lethe.bench.Candidate
import com.sunbeamforce.lethe.bench.Candidates
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.postgresql.PGConnection
import java.io.StringReader
import java.io.StringWriter
import java.sql.Connection

/**
 * COPY through pgjdbc's CopyManager on real PostgreSQL 16 and on Lethe. Each case runs setup statements, then either feeds [input] to `COPY ... FROM STDIN` or reads
 * `COPY ... TO STDOUT`, then selects what the tables hold; the row count, the output text (or the SQLSTATE of the failure) and the table contents must be identical.
 */
class CopyDifferentialTest {
    private class Case(val name: String, val setup: List<String>, val copy: String, val input: String?, val check: String)

    private val tableSetup = listOf("create table t (id int primary key, name text, price numeric(8,2), ok boolean, at timestamp)")
    private val cases = listOf(
        Case("text in", tableSetup, "copy t from stdin", "1\talice\t9.50\tt\t2026-01-02 03:04:05\n2\tbob\t\\N\tf\t\\N\n", "select * from t order by id"),
        Case("text in with column list and defaults", listOf("create table t (id serial primary key, name text, n int default 7)"), "copy t (name) from stdin", "a\nb\n", "select * from t order by id"),
        Case("text escapes", listOf("create table t (id int, s text)"), "copy t from stdin", "1\ta\\tb\\nc\\\\d\n2\t\\x41\\101\n", "select id, s, length(s) from t order by id"),
        Case("end marker", listOf("create table t (id int)"), "copy t from stdin", "1\n2\n\\.\n3\n", "select * from t order by id"),
        Case("crlf lines", listOf("create table t (id int, s text)"), "copy t from stdin", "1\tx\r\n2\ty\r\n", "select * from t order by id"),
        Case("csv in", listOf("create table t (id int, s text, n int)"), "copy t from stdin with (format csv)", "1,hello,5\n2,\"with,comma\",\n3,\"say \"\"hi\"\"\",7\n4,\"multi\nline\",8\n", "select id, s, n from t order by id"),
        Case("csv header and null", listOf("create table t (id int, s text)"), "copy t from stdin with (format csv, header true, null 'NA')", "id,s\n1,NA\n2,\"\"\n3,x\n", "select id, s, s is null as isnull from t order by id"),
        Case("csv delimiter and quote", listOf("create table t (a text, b text)"), "copy t from stdin with (format csv, delimiter ';', quote '''')", "x;'a;b'\n'c''d';e\n", "select a, b from t order by a"),
        Case("legacy syntax", listOf("create table t (id int, s text)"), "copy t from stdin with csv header", "id,s\n1,a\n", "select * from t"),
        Case("missing data", listOf("create table t (id int, s text)"), "copy t from stdin", "1\n", "select count(*) from t"),
        Case("extra data", listOf("create table t (id int, s text)"), "copy t from stdin", "1\ta\tb\n", "select count(*) from t"),
        Case("bad value", listOf("create table t (id int)"), "copy t from stdin", "1\nabc\n", "select count(*) from t"),
        Case("constraint violation rolls the whole copy back", listOf("create table t (id int primary key)"), "copy t from stdin", "1\n2\n1\n", "select count(*) from t"),
        Case("unterminated quote", listOf("create table t (s text)"), "copy t from stdin with (format csv)", "\"abc\n", "select count(*) from t"),
        Case("no such table", emptyList(), "copy nosuch from stdin", "1\n", "select 1"),
        Case("no such column", listOf("create table t (id int)"), "copy t (nope) from stdin", "1\n", "select 1"),
        Case("triggers and checks apply", listOf("create table t (id int check (id > 0), n int default 5)", "create function dbl() returns trigger language plpgsql as 'begin new.id := new.id * 2; return new; end'", "create trigger t_dbl before insert on t for each row execute function dbl()"), "copy t (id) from stdin", "1\n2\n", "select * from t order by id"),
        Case("check violation", listOf("create table t (id int check (id > 0))"), "copy t from stdin", "1\n-1\n", "select count(*) from t"),
        Case("text out", listOf("create table t (id int, name text, price numeric(8,2), ok boolean)", "insert into t values (1, 'a\tb', 1.50, true), (2, null, null, false), (3, E'x\\\\y\nz', 3, null)"), "copy t to stdout", null, "select 1"),
        Case("text out columns", listOf("create table t (id int, name text)", "insert into t values (1, 'a'), (2, 'b')"), "copy t (name, id) to stdout", null, "select 1"),
        Case("csv out", listOf("create table t (id int, s text)", "insert into t values (1, 'plain'), (2, 'with,comma'), (3, 'with \"quote\"'), (4, null), (5, ''), (6, E'multi\\nline')"), "copy t to stdout with (format csv, header)", null, "select 1"),
        Case("csv out force quote and null", listOf("create table t (a text, b int)", "insert into t values ('x', 1), (null, null)"), "copy t to stdout with (format csv, force_quote *, null 'NULL')", null, "select 1"),
        Case("query out", listOf("create table t (id int)", "insert into t values (3), (1), (2)"), "copy (select id * 10 as x from t order by id) to stdout", null, "select 1"),
        Case("out of a view is refused", listOf("create table t (id int)", "create view v as select * from t"), "copy v to stdout", null, "select 1"),
        Case("array and jsonb values", listOf("create table t (a int[], j jsonb)"), "copy t from stdin", "{1,2,3}\t{\"k\": [1, 2]}\n\\N\tnull\n", "select a, j from t order by a nulls last"),
        Case("domain check", listOf("create domain pos as int check (value > 0)", "create table t (n pos)"), "copy t from stdin", "5\n0\n", "select count(*) from t"),
    )

    private fun run(c: Connection, case: Case): String {
        val out = StringBuilder()
        c.autoCommit = true
        for (s in case.setup) c.createStatement().use { it.execute(s) }
        val mgr = (c as PGConnection).copyAPI
        try {
            if (case.input != null) out.append("rows=").append(mgr.copyIn(case.copy, StringReader(case.input)))
            else { val w = StringWriter(); out.append("rows=").append(mgr.copyOut(case.copy, w)).append("\n").append(w.toString().replace("\t", "<TAB>")) }
        } catch (e: java.sql.SQLException) { out.append("error ").append(e.sqlState) }
        out.append("\n--\n")
        try {
            c.createStatement().use { st -> st.executeQuery(case.check).use { rs -> val n = rs.metaData.columnCount; while (rs.next()) out.append((1..n).joinToString("|") { rs.getString(it) ?: "<null>" }).append("\n") } }
        } catch (e: java.sql.SQLException) { out.append("check error ").append(e.sqlState) }
        return out.toString()
    }

    /** Deliberate difference: PostgreSQL would write or read a file on the server; an in-memory test database has none, so Lethe refuses with 0A000. */
    @Test fun serverFilesAndProgramsAreRefused() {
        val lethe: Candidate = Candidates.byId("lethe").also { it.start() }
        val db = lethe.createDatabase()
        try {
            db.connect().use { c ->
                c.createStatement().use { it.execute("create table t (id int)") }
                for (sql in listOf("copy t to '/tmp/x.txt'", "copy t from '/tmp/x.txt'", "copy t to program 'cat'")) {
                    val e = org.junit.jupiter.api.Assertions.assertThrows(java.sql.SQLException::class.java) { c.createStatement().use { it.execute(sql) } }
                    assertEquals("0A000", e.sqlState, sql)
                }
            }
        } finally { runCatching { db.close() } }
    }

    /** The client abandons a COPY half way (CopyFail): nothing is loaded, the connection stays usable, in autocommit and inside a transaction. */
    @Test fun abortedCopyLeavesNothingBehind() {
        val results = listOf("zonky-c", "lethe").map { id ->
            val cand = Candidates.byId(System.getProperty("lethe.oracle", "zonky-c").takeIf { id == "zonky-c" } ?: id).also { it.start() }
            val db = cand.createDatabase()
            try {
                db.connect().use { c ->
                    c.createStatement().use { it.execute("create table t (id int)") }
                    val mgr = (c as PGConnection).copyAPI
                    val sb = StringBuilder()
                    val op = mgr.copyIn("copy t from stdin"); op.writeToCopy("1\n2\n".toByteArray(), 0, 4)
                    try { op.cancelCopy(); sb.append("cancel ok;") } catch (e: java.sql.SQLException) { sb.append("cancel ").append(e.sqlState).append(';') }
                    sb.append(c.createStatement().use { st -> st.executeQuery("select count(*) from t").use { rs -> rs.next(); rs.getInt(1) } })
                    c.autoCommit = false
                    val op2 = mgr.copyIn("copy t from stdin"); op2.writeToCopy("3\n".toByteArray(), 0, 2)
                    try { op2.cancelCopy() } catch (e: java.sql.SQLException) { sb.append(";tx cancel ").append(e.sqlState) }
                    try { c.createStatement().use { st -> st.executeQuery("select count(*) from t").use { rs -> rs.next(); sb.append(';').append(rs.getInt(1)) } } } catch (e: java.sql.SQLException) { sb.append(";after ").append(e.sqlState) }
                    c.rollback()
                    sb.append(";").append(c.createStatement().use { st -> st.executeQuery("select count(*) from t").use { rs -> rs.next(); rs.getInt(1) } })
                    sb.toString()
                }
            } finally { runCatching { db.close() } }
        }
        println("LETHECOPY abort: oracle=${results[0]} lethe=${results[1]}")
        assertEquals(results[0], results[1])
    }

    @Test fun copyBehavesLikePostgres() {
        val oracle: Candidate = Candidates.byId(System.getProperty("lethe.oracle", "zonky-c")).also { it.start() }
        val lethe: Candidate = Candidates.byId("lethe").also { it.start() }
        var diverging = 0
        for (case in cases) {
            val dbs = mutableListOf<BenchDatabase>()
            val results = listOf(oracle, lethe).map { cand -> val db = cand.createDatabase().also { dbs += it }; db.connect().use { c -> try { run(c, case) } catch (e: Exception) { "harness error: $e" } } }
            dbs.forEach { runCatching { it.close() } }
            val same = results[0] == results[1]
            if (!same) diverging++
            println("LETHECOPY ${case.name}: ${if (same) "same" else "DIFFERS\n  oracle: ${results[0].replace("\n", "\\n")}\n  lethe:  ${results[1].replace("\n", "\\n")}"}")
        }
        println("LETHECOPY $diverging of ${cases.size} cases differ")
        assertEquals(0, diverging, "COPY cases that differ from Postgres 16")
    }
}
