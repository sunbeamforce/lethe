// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class VacuumTest {
    private fun rows(s: EngineSession, sql: String) = (s.execute(sql).single() as Result.Rows).rows

    @Test fun updatingOneRowManyTimesStaysBounded() {
        val e = Engine(); val s = e.connect()
        s.execute("create table t (id int primary key, v int)"); s.execute("insert into t values (1, 0), (2, 0)")
        repeat(100_000) { s.execute("update t set v = v + 1 where id = 1") }
        val table = e.database.table("public", "t")!!
        assertEquals(100_000, rows(s, "select v from t where id = 1").single()[0])
        assertTrue(table.data.versionCount < 40_000, "dead versions are cleaned up: ${table.data.versionCount}")
        assertTrue(e.database.transactions.trackedXids < 40_000, "finished transaction ids are forgotten: ${e.database.transactions.trackedXids}")
        assertEquals(2, rows(s, "select count(*) from t").single()[0].toString().toInt(), "both rows still there")
        // the unique index still answers correctly after cleaning
        s.execute("insert into t values (3, 0)")
        val e2 = org.junit.jupiter.api.Assertions.assertThrows(com.sunbeamforce.lethe.engine.types.PgException::class.java) { s.execute("insert into t values (3, 1)") }
        assertEquals("23505", e2.sqlState)
    }

    @Test fun anOpenRepeatableReadTransactionKeepsItsVersions() {
        val e = Engine(); val a = e.connect(); val b = e.connect()
        a.execute("create table t (id int primary key, v int)"); a.execute("insert into t values (1, 0)")
        a.execute("begin isolation level repeatable read")
        assertEquals(0, rows(a, "select v from t where id = 1").single()[0])
        repeat(14_000) { b.execute("update t set v = v + 1 where id = 1") }             // enough writes to trigger the cleanup several times
        assertEquals(0, rows(a, "select v from t where id = 1").single()[0], "the old snapshot still sees its version")
        a.execute("commit")
        assertEquals(14_000, rows(a, "select v from t where id = 1").single()[0])
        repeat(12_000) { b.execute("update t set v = v + 1 where id = 1") }             // with the snapshot gone the old versions can go
        assertTrue(e.database.table("public", "t")!!.data.versionCount < 12_000, "old versions were released after the snapshot ended: ${e.database.table("public", "t")!!.data.versionCount}")
    }

    @Test fun rolledBackWritesAreCleanedToo() {
        val e = Engine(); val s = e.connect()
        s.execute("create table t (id int primary key, v int)")
        repeat(25_000) { s.execute("begin"); s.execute("insert into t values (1, 1)"); s.execute("rollback") }
        assertTrue(e.database.table("public", "t")!!.data.versionCount < 20_000)
        s.execute("insert into t values (1, 1)")
        assertEquals(1, rows(s, "select count(*) from t").single()[0].toString().toInt())
    }

    @Test fun plainIndexesSurviveCleanupAndStayExact() {
        val e = Engine(); val s = e.connect()
        s.execute("create table t (id int primary key, g int, v int)"); s.execute("create index t_g on t (g)")
        s.execute("insert into t select x, x % 10, 0 from generate_series(1, 200) x")
        repeat(15_000) { i -> s.execute("update t set g = ${i % 10}, v = v + 1 where id = ${1 + i % 200}") }       // rows move between index keys; cleanup runs along the way
        val viaIndex = rows(s, "select count(*) from t where g = 3").single()[0]
        val viaScan = rows(s, "select count(*) from t where g + 0 = 3").single()[0]
        assertEquals(viaScan, viaIndex, "the index and a full scan agree")
        assertEquals(200, rows(s, "select count(*) from t where g in (0,1,2,3,4,5,6,7,8,9)").single()[0].toString().toInt())
        assertTrue(e.database.table("public", "t")!!.data.versionCount < 20_000)
    }
}
