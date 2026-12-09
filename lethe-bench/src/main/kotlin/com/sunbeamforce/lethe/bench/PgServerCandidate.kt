// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.bench

import java.sql.DriverManager
import java.util.concurrent.atomic.AtomicInteger

/**
 * Base for candidates that are a real Postgres server (Testcontainers, zonky): databases are created with
 * `CREATE DATABASE`, clones with `CREATE DATABASE ... TEMPLATE`.
 */
abstract class PgServerCandidate : Candidate {
    protected abstract val host: String
    protected abstract val port: Int
    protected abstract val adminUser: String
    protected abstract val adminPassword: String
    private val counter = AtomicInteger()

    override val supportsTemplates = true

    private fun urlFor(db: String) = "jdbc:postgresql://$host:$port/$db"

    private fun admin(sql: String) {
        DriverManager.getConnection(urlFor("postgres"), adminUser, adminPassword).use { c ->
            c.createStatement().use { it.execute(sql) }
        }
    }

    private fun database(name: String) = BenchDatabase(
        name, urlFor(name), adminUser, adminPassword,
        onClose = { runCatching { admin("drop database if exists \"$name\" with (force)") } },
    )

    override fun createDatabase(): BenchDatabase {
        val name = "bench_${counter.incrementAndGet()}_${System.nanoTime() % 100000}"
        admin("create database \"$name\"")
        return database(name)
    }

    override fun createDatabaseFromTemplate(template: BenchDatabase): BenchDatabase {
        val name = "bench_${counter.incrementAndGet()}_${System.nanoTime() % 100000}"
        admin("create database \"$name\" template \"${template.name}\"")
        return database(name)
    }

    companion object {
        /** Server flags used by the "tuned" variants: what a performance-conscious team would run for tests. */
        val TUNED_FLAGS = linkedMapOf(
            "fsync" to "off",
            "synchronous_commit" to "off",
            "full_page_writes" to "off",
        )
    }
}
