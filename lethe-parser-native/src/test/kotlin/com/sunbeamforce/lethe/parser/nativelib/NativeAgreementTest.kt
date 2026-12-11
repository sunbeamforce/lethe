// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.parser.nativelib

import com.sunbeamforce.lethe.sql.ParserBackend
import com.sunbeamforce.lethe.sql.ParserResult
import com.sunbeamforce.lethe.sql.ParserResourceException
import com.sunbeamforce.lethe.sql.WasmParser

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The WebAssembly backend against the native one: the same text for trees, errors (message, position, line, context) and PL/pgSQL, for 16 and 17. Native cases skip when no native library is built. */
class NativeAgreementTest {
    private val wasm: ParserBackend = WasmParser
    private fun nativeOrSkip(major: Int): ParserBackend {
        val loaded = runCatching { PgQueryNative.forMajor(major) }
        // the CI native jobs set -Dlethe.require.native=true: a library that does not load there is a failure, not a skip
        if (System.getProperty("lethe.require.native") == "true") loaded.getOrThrow()
        assumeTrue(loaded.isSuccess, "no native parser library for PostgreSQL $major on this machine (tools/build-native.sh)")
        return NativeParser()
    }

    // `line` is the line inside PostgreSQL's own C source (scan.l, pl_gram.y) where the error was raised: it differs between builds of the same libpg_query and nothing uses it, so it is not compared
    private fun same(a: ParserResult, b: ParserResult, what: String) {
        assertEquals(b.json, a.json, "tree for $what")
        val x = a.error; val y = b.error
        assertEquals(y == null, x == null, "error presence for $what")
        if (x != null && y != null) assertEquals(listOf(y.message, y.cursorPosition, y.context, y.function, y.file), listOf(x.message, x.cursorPosition, x.context, x.function, x.file), "error for $what")
    }

    private val statements = listOf(
        "select 1", "select * from t where a = \$1 and b in (1,2,3)", "insert into t(a,b) values (1,'x') on conflict (a) do update set b = excluded.b returning *",
        "fetch all from c", "fetch forward 2147483647 from c", "fetch 5 from c", "fetch backward all from c", "move absolute -3 in c",
        "select 'é ü 日本語 😀', E'tab\\t', \$\$dollar\$\$", "select \"naïve\" from \"日本\"", "select 1;select 2;", "", "   ", "-- only a comment",
        "create table t (a int primary key, b text generated always as (a::text) stored)", "create function f() returns int language sql as 'select 1'",
        "select (select max(a) from t) over_x, row_number() over (partition by b order by a) from t", "with recursive r(n) as (select 1 union all select n+1 from r where n < 5) search depth first by n set o select * from r",
        // syntax errors: message, position, line and context must match
        "selec 1", "select from where", "select 1 +", "select 'unterminated", "create table (", "select * from t where", "select 1;\nselect 2 2;\nselect 3", "insert into t values (1,", "select é é from",
        "select 1 from t order by", "alter table t add column", "update set a = 1", "select \$\$never closed",
    )
    private val plpgsql = listOf(
        "create function f(a int) returns int language plpgsql as \$\$ declare x int := a; begin if x > 1 then return x; end if; for i in 1..3 loop x := x + i; end loop; return x; exception when others then return -1; end \$\$",
        "create function g() returns void language plpgsql as \$\$ begin raise notice 'hi %', 1; perform pg_sleep(0); end \$\$",
        "create function h() returns void language plpgsql as \$\$ begin if then end \$\$", "create function k() returns int language plpgsql as \$\$ begin return; \$\$",
    )

    @Test fun treesAndErrorsMatchNative() { for (major in listOf(16, 17)) { val nat = nativeOrSkip(major); for (s in statements) same(wasm.parse(s, major), nat.parse(s, major), "[$major] $s") } }
    @Test fun plpgsqlMatchesNative() { for (major in listOf(16, 17)) { val nat = nativeOrSkip(major); for (s in plpgsql) same(wasm.parsePlpgsql(s, major), nat.parsePlpgsql(s, major), "[$major] $s") } }

    @Test fun deepInputsGiveTheNativeAnswerOrACleanStackDepthError() {
        val inList = "select 1 where x in (" + (1..100_000).joinToString(",") + ")"
        val inputs = listOf("select " + "(".repeat(1500) + "1" + ")".repeat(1500), inList, "select " + (1..3_000).joinToString(" + "))
        for (s in inputs) {
            val w = wasm.parse(s, 16)
            assertTrue(w.json != null || w.error != null)
            runCatching { nativeOrSkip(16) }.getOrNull()?.let { same(w, it.parse(s, 16), "large input (${s.length} chars)") }
        }
        // deeper than native code survives (it crashes the JVM): the large-stack thread still answers, or reports a clean stack depth error
        val tooDeep = "select " + (1..60_000).joinToString(" + ")
        val r = runCatching { wasm.parse(tooDeep, 16) }
        assertTrue(r.isSuccess || (r.exceptionOrNull() as? ParserResourceException)?.kind == ParserResourceException.Kind.STACK_DEPTH, r.exceptionOrNull().toString())
        assertTrue(wasm.parse("select 1", 16).json != null)
    }


}

class NativeSelectionTest {
    @org.junit.jupiter.api.Test fun theServiceLoaderFindsTheNativeBackend() {
        assertEquals("native", java.util.ServiceLoader.load(ParserBackend::class.java).first { it.name == "native" }.name)
    }
}
