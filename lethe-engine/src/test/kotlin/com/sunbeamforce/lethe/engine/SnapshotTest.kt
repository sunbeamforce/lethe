// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.PgException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SnapshotTest {
    private fun rows(s: EngineSession, sql: String): List<List<Any?>> = (s.execute(sql).single() as Result.Rows).rows.map { it.toList() }

    @Test fun restoreBringsBackRowsSequencesAndIndexes() {
        val engine = Engine(); val s = engine.connect()
        s.execute("create table t (id serial primary key, name text unique, n int)")
        s.execute("create index t_n on t (n)")
        s.execute("insert into t (name, n) values ('a', 1), ('b', 2)")
        val snap = engine.database.snapshot()
        assertFalse(engine.database.changedSince(snap))

        s.execute("insert into t (name, n) values ('c', 3)")
        s.execute("update t set name = 'z' where name = 'a'")
        s.execute("delete from t where name = 'b'")
        s.execute("create table extra (x int)")
        s.execute("create sequence extra_seq")
        assertTrue(engine.database.changedSince(snap))

        engine.database.restore(snap)
        assertEquals(listOf(listOf(1, "a", 1), listOf(2, "b", 2)), rows(s, "select id, name, n from t order by id"))
        assertEquals(listOf(listOf(2)), rows(s, "select n from t where n = 2"))          // the plain index works again
        assertThrows(PgException::class.java) { s.execute("insert into t (name) values ('a')") }          // the unique index is back
        assertEquals(listOf(listOf(4L)), rows(s, "select nextval('t_id_seq')"))          // back at 2, the rejected insert took 3
        engine.database.restore(snap)
        assertEquals(listOf(listOf(3L)), rows(s, "select nextval('t_id_seq')"))          // restored to the position at the snapshot
        assertThrows(PgException::class.java) { s.execute("select * from extra") }
        assertThrows(PgException::class.java) { s.execute("select nextval('extra_seq')") }

    }

    @Test fun restoreWorksOnTheSameConnectionAndRefusesAlteredTables() {
        val engine = Engine(); val s = engine.connect()
        s.execute("create table t (id int primary key)"); s.execute("insert into t values (1)")
        val snap = engine.database.snapshot()
        s.execute("insert into t values (2)")
        engine.database.restore(snap)
        engine.database.restore(snap)          // idempotent
        assertEquals(listOf(listOf(1)), rows(s, "select id from t"))
        s.execute("alter table t add column extra int")
        assertThrows(IllegalStateException::class.java) { engine.database.restore(snap) }
    }

    @Test fun restoreRefusesWhileATransactionRuns() {
        val engine = Engine(); val s = engine.connect(); val other = engine.connect()
        s.execute("create table t (id int)")
        val snap = engine.database.snapshot()
        other.execute("begin")
        assertThrows(IllegalStateException::class.java) { engine.database.restore(snap) }
        other.execute("rollback")
        engine.database.restore(snap)
    }
}
