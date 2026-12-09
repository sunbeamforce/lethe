// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.Text

/**
 * Canned answers for a few exact statements that client libraries send during connection setup and whose general form needs features the
 * engine does not have yet (set-returning functions, array literals). Each shim is matched by the statement's exact leading text, so it cannot
 * change the meaning of anything else. They are listed in the compatibility matrix as shims and replaced by the real implementation in M1.6.
 */
internal object ClientShims {
    /** pgjdbc `DatabaseMetaData.getSQLKeywords()`, which Hibernate calls to choose a dialect: the PostgreSQL 16 non-SQL:2003 keywords, captured from a real server. */
    private val keywords: String by lazy { ClientShims::class.java.getResourceAsStream("pgjdbc-sql-keywords.txt")!!.readBytes().toString(Charsets.UTF_8).trim() }

    fun match(sql: String): Prepared? {
        val s = sql.trimStart()
        if (s.startsWith("select string_agg(word, ',') from pg_catalog.pg_get_keywords()", ignoreCase = true)) return single("string_agg", keywords)
        return null
    }

    private fun single(name: String, value: String): Prepared {
        val cols = listOf(ColumnInfo(name, Text))
        return Prepared("shim:$name", emptyList(), cols, true) { Result.Rows(cols, listOf(arrayOf<Any?>(value))) }
    }
}
