// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.sql

/** Measures the hand-written JSON reader: per-statement steady-state cost and first-call cost in a fresh JVM. `java -cp ... com.sunbeamforce.lethe.sql.JsonBenchMainKt`. */
fun main() {
    val trees = Statements.all.filter { it.valid }.map { (PgQuery.parseJson(it.sql) as ParseOutcome.Ok).value }
    val t0 = System.nanoTime(); JsonReader.parse(trees[0]); val first = (System.nanoTime() - t0) / 1000
    repeat(20) { trees.forEach { JsonReader.parse(it) } }
    val n = 30; val t = System.nanoTime(); repeat(n) { trees.forEach { JsonReader.parse(it) } }
    val perStmt = (System.nanoTime() - t) / 1000.0 / n / trees.size
    println("JSONBENCH reader: first call=$first us, steady state=${"%.1f".format(perStmt)} us per statement, avg tree size=${trees.sumOf { it.length } / trees.size} chars")
}
