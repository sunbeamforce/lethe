// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.PgException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

/** The DETAIL line of a unique violation on an expression index, as PostgreSQL 16 prints it (texts taken from a real server). */
class UniqueDetailTest {
    private fun detail(s: EngineSession, sql: String) = assertThrows(PgException::class.java) { s.execute(sql) }.detail

    @Test fun expressionKeysPrintLikeThePostgresIndexColumns() {
        val s = Engine().connect()
        s.execute("create table w (id int primary key, owner int, n text, v varchar(20), d date)")
        s.execute("create unique index w1 on w (owner, lower(n))"); s.execute("create unique index w2 on w (lower(v))"); s.execute("create unique index w3 on w ((owner + 1), (d + 1))")
        s.execute("insert into w values (1, 1, 'A', 'B', '2020-01-01')")
        assertEquals("Key (owner, lower(n))=(1, a) already exists.", detail(s, "insert into w values (2, 1, 'a', 'x', '2021-01-01')"))
        assertEquals("Key (lower(v::text))=(b) already exists.", detail(s, "insert into w values (3, 2, 'z', 'b', '2021-01-01')"))
        assertEquals("Key ((owner + 1), (d + 1))=(2, 2020-01-02) already exists.", detail(s, "insert into w values (4, 1, 'q', 'q', '2020-01-01')"))
    }
}
