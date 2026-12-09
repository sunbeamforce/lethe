// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.PgException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TempTablesTest {
    private fun rows(s: EngineSession, sql: String): List<List<Any?>> = (s.execute(sql).single() as Result.Rows).rows.map { it.toList() }

    @Test fun theEndOfASessionDropsItsTemporaryObjectsAndSchema() {
        val engine = Engine(); val a = engine.connect(); val b = engine.connect()
        a.execute("create temp table t (id serial primary key, v int)")
        a.execute("create view tv as select * from t")
        assertEquals(listOf(listOf(3L)), rows(b, "select count(*) from pg_class where relname in ('t', 'tv', 't_id_seq')"))
        assertEquals(listOf(listOf(1L)), rows(b, "select count(*) from pg_namespace where nspname like 'pg_temp_%'"))
        a.close()
        assertEquals(listOf(listOf(0L)), rows(b, "select count(*) from pg_class where relname in ('t', 'tv', 't_id_seq')"))
        assertEquals(listOf(listOf(0L)), rows(b, "select count(*) from pg_namespace where nspname like 'pg_temp_%'"))
    }

    @Test fun anotherSessionDoesNotFindTheTableByName() {
        val engine = Engine(); val a = engine.connect(); val b = engine.connect()
        a.execute("create temp table only_mine (x int)")
        assertThrows(PgException::class.java) { b.execute("select * from only_mine") }
        b.execute("create temp table only_mine (x int)")                  // the same name in the other session's schema
        a.execute("insert into only_mine values (1)")
        assertEquals(listOf(listOf(0L)), rows(b, "select count(*) from only_mine"))
    }

    @Test fun aCloneStartsWithoutTemporaryObjects() {
        val engine = Engine(); val a = engine.connect()
        a.execute("create table perm (x int)"); a.execute("create temp table tmp (x int)")
        val clone = Cloning.clone(engine.database, "copy")
        assertEquals(listOf("perm"), clone.allTables().map { it.name })
        assertFalse(clone.schemaNames().any { it.startsWith("pg_temp_") })
    }

    @Test fun discardTempEmptiesTheSchemaAndTheSessionCanStartAgain() {
        val engine = Engine(); val a = engine.connect()
        a.execute("create temp table t (x int)")
        a.execute("discard temp")
        assertThrows(PgException::class.java) { a.execute("select * from t") }
        a.execute("create temp table t (x int)")
        a.execute("insert into t values (1)")
        assertEquals(listOf(listOf(1L)), rows(a, "select count(*) from t"))
    }

    @Test fun aSnapshotRestoreDoesNotBreakLaterTemporaryTables() {
        val engine = Engine(); val a = engine.connect()
        val snap = engine.database.snapshot()
        a.execute("create temp table t (x int)")
        engine.database.restore(snap)
        assertThrows(PgException::class.java) { a.execute("select * from t") }
        a.execute("create temp table t (x int)")
        assertTrue(rows(a, "select 1 from t").isEmpty())
    }
}
