// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RelationSizeTest {
    private fun rows(s: EngineSession, sql: String) = (s.execute(sql).single() as Result.Rows).rows
    private fun long(s: EngineSession, sql: String) = rows(s, sql)[0][0].toString().toLong()

    @Test fun indexSizesAndForks() {
        val s = Engine().connect()
        s.execute("create table e (id int primary key)")
        assertEquals(8192L, long(s, "select pg_relation_size('e_pkey')"), "an empty index is its meta page")
        assertEquals(1, rows(s, "select relpages from pg_class where relname = 'e_pkey'")[0][0].toString().toInt())
        s.execute("create table t (id int primary key, g int, pad text)")
        s.execute("insert into t select i, i % 50, repeat('x', 40) from generate_series(1, 3000) i")
        s.execute("create index t_g on t (g)")
        assertTrue(long(s, "select pg_relation_size('t_pkey')") >= 10 * 8192L, "a 3000-row primary key takes several pages")
        assertEquals(0L, long(s, "select pg_indexes_size('t_pkey')"))
        // the toast index of the text column and the free-space map add to the table size, not to the relation size
        assertEquals(long(s, "select pg_relation_size('t')") + 8192L + 3 * 8192L, long(s, "select pg_table_size('t')"))
        // pg_class keeps what the build saw until ANALYZE counts again
        assertEquals(3000f, (rows(s, "select reltuples from pg_class where relname = 't_g'")[0][0] as Number).toFloat())
        s.execute("insert into t select 3000 + i, 1, 'y' from generate_series(1, 500) i")
        assertEquals(3000f, (rows(s, "select reltuples from pg_class where relname = 't_g'")[0][0] as Number).toFloat())
        s.execute("analyze t")
        assertEquals(3500f, (rows(s, "select reltuples from pg_class where relname = 't_g'")[0][0] as Number).toFloat())
    }
}
