// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.server

/** Standalone server: `java -cp ... com.sunbeamforce.lethe.server.MainKt [port]` (default 5433), loopback only. Stops on Ctrl-C. */
public fun main(args: Array<String>) {
    val server = LetheServer(port = args.firstOrNull()?.toInt() ?: 5433)
    println("Lethe listening on ${server.jdbcUrl}")
    Thread.currentThread().join()
}
