// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.bench

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import java.sql.DriverManager
import java.util.Properties

/**
 * Probes how pglite4j 0.0.3 behaves after a SQL error, with statements closed properly and with different query modes.
 * Each variant needs a fresh JVM-wide instance, so run one variant per JVM: `-Dlethe.probe=closed|simple|rollback`.
 * Asserts nothing; output informs the adapter and the maintainer report.
 */
@EnabledIfSystemProperty(named = "lethe.probe", matches = ".+") // poisons the pglite instance of the JVM, so opt-in only
class PgliteProbeTest {
    private fun tryIt(label: String, f: () -> Any?) =
        println("PROBE[${System.getProperty("lethe.probe")}] $label: " + runCatching { f() }.fold({ "ok $it" }, { "FAIL ${it.javaClass.simpleName}: ${it.message?.lineSequence()?.first()?.take(90)}" }))

    @Test
    fun probe() {
        Class.forName("io.roastedroot.pglite4j.jdbc.PgLiteDriver")
        val variant = System.getProperty("lethe.probe", "closed")
        val props = Properties().apply { setProperty("user", "postgres"); setProperty("password", "postgres"); if (variant == "simple") setProperty("preferQueryMode", "simple") }
        val c = DriverManager.getConnection("jdbc:pglite:memory://", props)
        if (variant == "rollback") c.autoCommit = false
        c.createStatement().use { it.execute("create table probe(a int primary key)") }
        c.createStatement().use { it.executeUpdate("insert into probe values (1)") }
        if (variant == "rollback") c.commit()
        tryIt("duplicate insert (error expected)") { c.createStatement().use { it.executeUpdate("insert into probe values (1)") } }
        if (variant == "rollback") tryIt("rollback") { c.rollback() }
        tryIt("next statement") { c.createStatement().use { s -> s.executeQuery("select 1").use { it.next(); it.getInt(1) } } }
        tryIt("another statement") { c.createStatement().use { s -> s.executeQuery("select count(*) from probe").use { it.next(); it.getInt(1) } } }
        tryIt("new connection") { DriverManager.getConnection("jdbc:pglite:memory://", props).use { n -> n.createStatement().use { s -> s.executeQuery("select 2").use { it.next(); it.getInt(1) } } } }
        c.close()
    }
}
