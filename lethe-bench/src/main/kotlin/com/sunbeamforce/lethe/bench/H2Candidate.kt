// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.bench

import java.util.concurrent.atomic.AtomicInteger

/** H2 in `MODE=PostgreSQL`, in-process: the incumbent for most Spring Boot test suites. */
class H2Candidate : Candidate {
    override val id = "h2-pg-mode"
    override val supportsTemplates = false
    private companion object { /** Shared by every instance: in-memory databases stay alive (DB_CLOSE_DELAY=-1), so names must be unique per JVM. */ val counter = AtomicInteger() }

    override fun start() { Class.forName("org.h2.Driver") }

    override fun createDatabase(): BenchDatabase {
        val name = "bench${counter.incrementAndGet()}"
        return BenchDatabase(name, "jdbc:h2:mem:$name;MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "")
    }

    override fun describe() = mapOf("engine" to "H2", "version" to org.h2.engine.Constants.VERSION, "mode" to "PostgreSQL")
    override fun close() {}
}
