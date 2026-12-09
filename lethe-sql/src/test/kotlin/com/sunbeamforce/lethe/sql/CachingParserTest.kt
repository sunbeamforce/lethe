// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.sql

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

class CachingParserTest {
    private class Counting : ParserBackend {
        val calls = AtomicInteger()
        override val name = "fake"
        override fun parse(sql: String, major: Int) = ParserResult.ok("{\"v\":$major,\"s\":\"${sql.length}\"}").also { calls.incrementAndGet() }
        override fun parsePlpgsql(sql: String, major: Int) = ParserResult.ok("[]").also { calls.incrementAndGet() }
    }

    @Test fun repeatsAreServedFromTheCacheAndKeysSeparateMajorAndKind() {
        val d = Counting(); val c = CachingParser(d)
        repeat(5) { c.parse("select 1", 16) }
        assertEquals(1, d.calls.get())
        c.parse("select 1", 17); c.parsePlpgsql("select 1", 16)
        assertEquals(3, d.calls.get())
    }

    @Test fun hugeTextsAreNotCachedAndTheCacheStaysBounded() {
        val d = Counting(); val c = CachingParser(d)
        val huge = "x".repeat(30_000); c.parse(huge, 16); c.parse(huge, 16)
        assertEquals(2, d.calls.get())
        repeat(20_000) { c.parse("select $it", 16) }
        val before = d.calls.get(); c.parse("select 19999", 16)
        assertEquals(before, d.calls.get())  // recent entry still cached
        c.parse("select 0", 16)
        assertEquals(before + 1, d.calls.get())  // oldest was evicted
    }
}

class ParserSelectionTest {
    @org.junit.jupiter.api.Test fun defaultIsWasmAndChoicesAreLoud() {
        assertEquals("wasm", ParserBackends.select(null).name)
        assertEquals("wasm", ParserBackends.select(" WASM ").name)
        val e = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException::class.java) { ParserBackends.select("native") }  // this module's tests have no native module on the classpath
        org.junit.jupiter.api.Assertions.assertTrue(e.message!!.contains("lethe-parser-native"))
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) { ParserBackends.select("bogus") }
    }
}
