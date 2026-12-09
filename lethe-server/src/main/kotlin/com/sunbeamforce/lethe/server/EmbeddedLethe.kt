// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.server

import com.sunbeamforce.lethe.engine.DataSnapshot
import com.sunbeamforce.lethe.engine.changedSince
import com.sunbeamforce.lethe.engine.restore
import com.sunbeamforce.lethe.engine.snapshot

/**
 * A Lethe server on a free loopback port for one test class or Spring context, with the means to put the data back to its migrated state between tests.
 *
 * Typical use: start it, run the migrations (Flyway, Liquibase or plain scripts) through [jdbcUrl], call [markMigrated], then [reset] after each test.
 * [reset] keeps open connections valid (a connection pool survives it) and costs nothing when the test wrote nothing.
 */
public class EmbeddedLethe(public val databaseName: String = "lethe") : AutoCloseable {
    internal val server: LetheServer = LetheServer()
    public val port: Int get() = server.port
    public val jdbcUrl: String get() = "jdbc:postgresql://127.0.0.1:${server.port}/$databaseName"
    /** The server does not check credentials; pgjdbc wants a user name. */
    public val username: String = "lethe"
    public val password: String = ""

    @Volatile private var snapshot: DataSnapshot? = null
    public val isMarked: Boolean get() = snapshot != null

    /** Remembers the data as it is now as the state every [reset] returns to (call it after the migrations ran). */
    public fun markMigrated() { snapshot = server.database(databaseName).snapshot(); server.recordEvent("mark", databaseName) }

    /** Back to the state of [markMigrated] if anything was written since; returns whether a restore happened. */
    public fun reset(): Boolean {
        val s = snapshot ?: return false
        val db = server.database(databaseName)
        if (!db.changedSince(s)) return false
        db.restore(s)
        server.recordEvent("reset", databaseName)
        return true
    }

    override fun close(): Unit = server.close()
}
