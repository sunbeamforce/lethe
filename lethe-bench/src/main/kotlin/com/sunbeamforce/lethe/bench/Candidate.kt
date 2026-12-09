// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.bench

import java.sql.Connection
import java.sql.DriverManager

/** One database a test would use: a JDBC URL plus credentials. Closing it releases what the candidate allocated for it. */
class BenchDatabase(
    val name: String,
    val jdbcUrl: String,
    val user: String,
    val password: String,
    private val onClose: () -> Unit = {},
) : AutoCloseable {
    fun connect(): Connection = DriverManager.getConnection(jdbcUrl, user, password)
    /** A session that logs in as [role] (a role with LOGIN; the test servers trust local logins, so the password is not checked). */
    fun connectAs(role: String): Connection = DriverManager.getConnection(jdbcUrl, role, password)
    override fun close() = onClose()
}

/**
 * A database engine under test in the bake-off. Every candidate is driven through this one interface so each
 * measurement runs identically (see working plan M0-foundations (not in this repository), WP2).
 */
interface Candidate : AutoCloseable {
    /** Stable identifier used in results, e.g. `testcontainers-tuned`. */
    val id: String

    /** True when [createDatabaseFromTemplate] is a cheap clone of an already-migrated database. */
    val supportsTemplates: Boolean

    /** Starts the engine. Idempotent. */
    fun start()

    /** A fresh, empty, ready database. */
    fun createDatabase(): BenchDatabase

    /** A fresh database that starts as a copy of [template] (which must have no open connections). */
    fun createDatabaseFromTemplate(template: BenchDatabase): BenchDatabase =
        throw UnsupportedOperationException("$id has no template cloning")

    /** Facts to record with every result: versions, architecture, flags. */
    fun describe(): Map<String, String>

    /** Resident memory of engine processes outside the JVM (a server process, a container), or null when in-process. */
    fun engineMemoryBytes(): Long? = null
}

/** Reads `select version()` so results record what Postgres actually ran (including CPU architecture). */
fun BenchDatabase.serverVersion(): String =
    connect().use { c -> c.createStatement().use { s -> s.executeQuery("select version()").use { it.next(); it.getString(1) } } }
