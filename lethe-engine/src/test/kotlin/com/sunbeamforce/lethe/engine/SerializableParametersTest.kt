// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** A parameterised statement in a SERIALIZABLE transaction (found by Hibernate's locking tests: the read tracking evaluated `$n` with no parameters and failed with an internal error). */
class SerializableParametersTest {
    @Test fun parameterisedUpdateAndLockingSelectRunInSerializable() {
        val s = Engine().connect()
        s.execute("create table item (id int primary key, version int)")
        s.execute("insert into item values (1, 0), (2, 0)")
        s.execute("begin isolation level serializable")
        val sel = s.prepare("select version from item where id = \$1 for share")
        assertEquals(listOf(0), (s.execute(sel, listOf(1)) as Result.Rows).rows.map { it[0] })
        val upd = s.prepare("update item set version = \$1 where id = \$2 and version = \$3")
        s.execute(upd, listOf(1, 1, 0))
        assertEquals(listOf(1), (s.execute(sel, listOf(1)) as Result.Rows).rows.map { it[0] })
        s.execute("commit")
    }
}

/** A WITH query is evaluated once per statement: the final SELECT sees the rows the data-modifying sibling deleted (found by Hibernate's bulk delete). */
class WithEvaluatedOnceTest {
    @Test fun finalSelectReadsTheSameRowsTheDeleteSaw() {
        val s = Engine().connect()
        s.execute("create table a (id int primary key)")
        s.execute("insert into a values (1), (2), (3)")
        val r = s.execute("with c as materialized (select id from a), d as (delete from a where id in (select id from c) returning id) select count(*) from c").single() as Result.Rows
        assertEquals(3L, (r.rows[0][0] as Number).toLong())
        assertEquals(0L, ((s.execute("select count(*) from a").single() as Result.Rows).rows[0][0] as Number).toLong())
    }
}
