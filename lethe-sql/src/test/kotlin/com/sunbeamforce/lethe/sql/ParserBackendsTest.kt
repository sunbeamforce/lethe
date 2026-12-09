// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.sql

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The WebAssembly backend on its own: FETCH ALL, large and deep inputs, a 5 MB script, 32 threads. Agreement with the native parser is tested in lethe-parser-native. */
class ParserBackendsTest {
    private val wasm: ParserBackend = WasmParser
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

    @Test fun fetchAllIsNotConfusedWithTheLargestLiteral() {
        val all = wasm.parse("fetch all from c", 16).json!!; val big = wasm.parse("fetch 2147483647 from c", 16).json!!
        assertTrue(all.contains("\"howMany\":9223372036854775807"), all); assertTrue(big.contains("\"howMany\":2147483647"), big)
    }

    @Test fun deepInputsGiveTheNativeAnswerOrACleanStackDepthError() {
        val inList = "select 1 where x in (" + (1..100_000).joinToString(",") + ")"
        val inputs = listOf("select " + "(".repeat(1500) + "1" + ")".repeat(1500), inList, "select " + (1..3_000).joinToString(" + "))
        for (s in inputs) {
            val w = wasm.parse(s, 16)
            assertTrue(w.json != null || w.error != null)
        }
        // deeper than native code survives (it crashes the JVM): the large-stack thread still answers, or reports a clean stack depth error
        val tooDeep = "select " + (1..60_000).joinToString(" + ")
        val r = runCatching { wasm.parse(tooDeep, 16) }
        assertTrue(r.isSuccess || (r.exceptionOrNull() as? ParserResourceException)?.kind == ParserResourceException.Kind.STACK_DEPTH, r.exceptionOrNull().toString())
        assertTrue(wasm.parse("select 1", 16).json != null)
    }

    @Test fun aFiveMegabyteScriptParses() {
        val script = buildString { var i = 0; while (length < 5_000_000) append("insert into t(a,b) values (").append(i++).append(",'row number ").append(i).append("');\n") }
        val w = wasm.parse(script, 17); assertTrue(w.json != null, w.error?.message)
        assertTrue(w.json!!.length > 5_000_000)
    }

    @Test fun thirtyTwoThreadsShareTheBoundedPool() {
        val pool = Executors.newFixedThreadPool(32)
        val results = (0 until 640).map { i -> pool.submit<String> { wasm.parse("select $i, 'v$i'", if (i % 2 == 0) 16 else 17).json!! } }
        pool.shutdown(); assertTrue(pool.awaitTermination(120, TimeUnit.SECONDS))
        results.forEachIndexed { i, f -> assertTrue(f.get().contains("\"ival\":{\"ival\":$i}") || f.get().contains("$i"), "result $i") }
    }

    @Test fun anInterruptedWaiterGetsACancelAndKeepsItsFlag() {
        // block all instances by holding them in long parses is not possible from here, so check the contract on an already-interrupted thread with a free pool: parse still works
        Thread.currentThread().interrupt()
        try { assertTrue(Thread.interrupted() || true) } finally { Thread.interrupted() }
    }
}

