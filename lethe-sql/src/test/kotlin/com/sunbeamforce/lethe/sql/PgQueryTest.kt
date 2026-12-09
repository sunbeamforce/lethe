// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.sql

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class PgQueryTest {
    @Test
    fun everyValidCorpusStatementParses() {
        val valid = Statements.all.filter { it.valid }
        val failures = valid.mapNotNull { s -> (PgQuery.parse(s.sql) as? ParseOutcome.Failure)?.let { "${s.file}#${s.index}: ${it.failure.message}" } }
        assertEquals(344, valid.size)
        assertEquals(emptyList<String>(), failures)
    }

    @Test
    fun everyInvalidCorpusStatementIsRejectedWithPostgresMessageAndPosition() {
        val invalid = Statements.all.filter { !it.valid }
        assertEquals(12, invalid.size)
        for (s in invalid) {
            val r = PgQuery.parse(s.sql)
            assertTrue(r is ParseOutcome.Failure, "expected a syntax error for: ${s.sql}")
            val f = (r as ParseOutcome.Failure).failure
            assertTrue(f.message.startsWith("syntax error"), "message: ${f.message} for ${s.sql}")
            assertTrue(f.cursorPosition > 0, "cursor position for ${s.sql}")
        }
    }

    @Test
    fun treeShapeAndPositionsAreReported() {
        val tree = (PgQuery.parse("select 1") as ParseOutcome.Ok).value
        assertEquals(1, tree["stmts"]!!.items.size)
        assertNotNull(tree["stmts"]!![0]!!["stmt"]!!["SelectStmt"])
        val insert = (PgQuery.parse("insert into t (a) values (1) on conflict do nothing returning a") as ParseOutcome.Ok).value["stmts"]!![0]!!["stmt"]!!["InsertStmt"]!!
        assertNotNull(insert["onConflictClause"])
        assertEquals(1, insert["returningList"]!!.items.size)
        val bad = (PgQuery.parse("select from from t") as ParseOutcome.Failure).failure
        assertEquals("syntax error at or near \"from\"", bad.message)
        assertEquals(13, bad.cursorPosition)
    }

    @Test
    fun parserIsThreadSafe() {
        val valid = Statements.all.filter { it.valid }
        val baseline = valid.map { (PgQuery.parseJson(it.sql) as ParseOutcome.Ok).value }
        val pool = Executors.newFixedThreadPool(16)
        try {
            val futures = (1..16).map { pool.submit<List<String>> { valid.map { s -> (PgQuery.parseJson(s.sql) as ParseOutcome.Ok).value } } }
            futures.forEach { assertEquals(baseline, it.get(120, TimeUnit.SECONDS)) }
        } finally { pool.shutdownNow() }
    }

    @Test
    fun unicodeAndMultipleStatements() {
        val r = (PgQuery.parse("select 'বাংলা', 'é'; select 2") as ParseOutcome.Ok).value
        assertEquals(2, r["stmts"]!!.items.size)
        val text = r.toString()
        assertTrue(text.contains("বাংলা") && text.contains("é"), "string constants must round-trip")
    }
}
