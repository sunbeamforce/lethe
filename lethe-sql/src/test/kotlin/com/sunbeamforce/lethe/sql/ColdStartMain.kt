// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.sql

/** Cold-start probe: time for the first and second parse in a fresh JVM with the selected parser (`-Dlethe.parser=wasm|native`, default wasm). `java -cp ... com.sunbeamforce.lethe.sql.ColdStartMainKt`. */
fun main() {
    val sql = "insert into owner (name, age) values (\$1, \$2) on conflict do nothing returning id"
    val t0 = System.nanoTime()
    ParserBackends.selected
    val t1 = System.nanoTime()
    PgQuery.parse(sql)
    val t2 = System.nanoTime()
    PgQuery.parse("select 2 from owner")
    val t3 = System.nanoTime()
    println("COLD parser=${ParserBackends.selected.name} select=${(t1 - t0) / 1_000_000} ms, first parse (load, instantiate, parse, JSON tree)=${(t2 - t1) / 1_000_000} ms, second distinct parse=${(t3 - t2) / 1000} us")
}
