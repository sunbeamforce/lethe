// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.bench

/**
 * Starts one candidate (default `zonky-c`, real PostgreSQL without Docker) with a fresh empty database and prints its connection details, so an external application
 * suite can be run against it (the G2 baselines): `java -cp <classpath> com.sunbeamforce.lethe.bench.ServeMainKt [candidate]`. Prints `SERVE <jdbc url> <user> <password>` and
 * runs until the process is stopped.
 */
fun main(args: Array<String>) {
    val candidate = Candidates.byId(args.firstOrNull() ?: "zonky-c").also { it.start() }
    val db = candidate.createDatabase()
    println("SERVE ${db.jdbcUrl} ${db.user} ${db.password}")
    System.out.flush()
    Thread.currentThread().join()
}
