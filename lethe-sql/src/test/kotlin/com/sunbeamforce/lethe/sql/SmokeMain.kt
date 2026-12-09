// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.sql

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Platform smoke test without JUnit (used inside Docker on Linux with a real Java 17): loads the library, parses the whole inventory, checks 16-thread determinism. */
fun main() {
    val valid = Statements.all.filter { it.valid }
    val invalid = Statements.all.filter { !it.valid }
    val okCount = valid.count { PgQuery.parse(it.sql) is ParseOutcome.Ok }
    val rejected = invalid.count { (PgQuery.parse(it.sql) as? ParseOutcome.Failure)?.failure?.message?.startsWith("syntax error") == true }
    val baseline = valid.map { (PgQuery.parseJson(it.sql) as ParseOutcome.Ok).value }
    val pool = Executors.newFixedThreadPool(16)
    val same = (1..16).map { pool.submit<List<String>> { valid.map { s -> (PgQuery.parseJson(s.sql) as ParseOutcome.Ok).value } } }.all { it.get(120, TimeUnit.SECONDS) == baseline }
    pool.shutdownNow()
    println("SMOKE java=${System.getProperty("java.version")} os=${System.getProperty("os.name")}/${System.getProperty("os.arch")} valid ok=$okCount/${valid.size} invalid rejected=$rejected/${invalid.size} 16 threads identical=$same")
    check(okCount == valid.size && rejected == invalid.size && same) { "smoke failed" }
}
