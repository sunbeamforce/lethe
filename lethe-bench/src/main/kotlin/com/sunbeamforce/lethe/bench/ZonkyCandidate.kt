// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.bench

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres

/**
 * zonky embedded-postgres: real Postgres binaries started from the JVM, no Docker. [tuned] applies the same server
 * flags as the Testcontainers tuned variant (tmpfs is not available on macOS, so the data directory stays on disk).
 */
class ZonkyCandidate(private val tuned: Boolean, private val cLocale: Boolean = false) : PgServerCandidate() {
    override val id = if (cLocale) "zonky-c" else if (tuned) "zonky-tuned" else "zonky-default"
    private var pg: EmbeddedPostgres? = null

    override val host = "localhost"
    override val port get() = pg!!.port
    override val adminUser = "postgres"
    override val adminPassword = "postgres"

    override fun start() {
        if (pg != null) return
        val b = EmbeddedPostgres.builder()
        if (tuned) TUNED_FLAGS.forEach { (k, v) -> b.setServerConfig(k, v) }
        b.setServerConfig("autovacuum", "off")          // no pruning, space reuse or automatic ANALYZE in the middle of a test (layout, plans and serializable schedules depend on that)
        if (cLocale) b.setLocaleConfig("locale", "C")      // bytewise text ordering, like Lethe's default (ADR 0008)
        pg = b.start()
    }

    override fun describe() = mapOf(
        "engine" to "zonky embedded-postgres 2.2.3", "binaries" to "16.16.0", "tuned" to tuned.toString(),
        "flags" to if (tuned) TUNED_FLAGS.entries.joinToString(",") { "${it.key}=${it.value}" } else "defaults",
        "arch" to System.getProperty("os.arch"),
    )

    /**
     * Resident memory of this instance's Postgres server: the postmaster is found by its `-D <data directory>` argument
     * (zonky detaches it, so it is not a child of the JVM) and its worker processes are added. Summing RSS counts shared
     * buffers once per process, so this overstates real memory use; report it as an upper bound.
     */
    override fun engineMemoryBytes(): Long? {
        val dataDir = EmbeddedPostgres::class.java.getDeclaredField("dataDirectory").also { it.isAccessible = true }.get(pg) as java.io.File
        val rows = ProcessBuilder("ps", "-axo", "pid=,ppid=,rss=,command=").start().inputStream.bufferedReader().readLines().mapNotNull { l ->
            val parts = l.trim().split(Regex("\\s+"), limit = 4)
            if (parts.size < 4) null else Triple(parts[0].toLongOrNull(), parts[1].toLongOrNull(), parts[2].toLongOrNull()) to parts[3]
        }.filter { it.first.first != null && it.first.second != null && it.first.third != null }
        val master = rows.firstOrNull { it.second.contains("-D ${dataDir.absolutePath}") }?.first?.first ?: return null
        val byParent = rows.groupBy { it.first.second }
        val stack = ArrayDeque(listOf(master)); var kb = rows.first { it.first.first == master }.first.third!!
        while (stack.isNotEmpty()) { val p = stack.removeLast(); byParent[p]?.forEach { kb += it.first.third!!; stack += it.first.first!! } }
        return kb * 1024
    }

    override fun close() { pg?.close(); pg = null }
}
