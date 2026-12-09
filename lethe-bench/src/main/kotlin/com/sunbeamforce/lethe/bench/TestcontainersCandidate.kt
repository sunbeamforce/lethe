// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.bench

import org.testcontainers.postgresql.PostgreSQLContainer

/**
 * Real Postgres 16 in Docker via Testcontainers 2.x. [tuned] adds `fsync=off`, `synchronous_commit=off`,
 * `full_page_writes=off` and keeps the data directory on tmpfs. Also serves as the correctness oracle (default form).
 */
class TestcontainersCandidate(private val tuned: Boolean) : PgServerCandidate() {
    override val id = if (tuned) "testcontainers-tuned" else "testcontainers-default"
    private var container: PostgreSQLContainer? = null

    override val host get() = container!!.host
    override val port get() = container!!.getMappedPort(5432)
    override val adminUser = "test"
    override val adminPassword = "test"

    override fun start() {
        if (container != null) return
        val c = PostgreSQLContainer(IMAGE).withUsername(adminUser).withPassword(adminPassword).withDatabaseName("postgres")
        if (tuned) {
            val cmd = mutableListOf("postgres")
            TUNED_FLAGS.forEach { (k, v) -> cmd += listOf("-c", "$k=$v") }
            c.withCommand(*cmd.toTypedArray())
            c.withTmpFs(mapOf("/var/lib/postgresql/data" to "rw"))
        }
        c.start()
        container = c
    }

    override fun describe() = mapOf(
        "engine" to "Postgres in Docker (Testcontainers)", "image" to IMAGE, "tuned" to tuned.toString(),
        "flags" to if (tuned) TUNED_FLAGS.entries.joinToString(",") { "${it.key}=${it.value}" } + ";tmpfs" else "defaults",
    )

    /** Container memory as reported by `docker stats` (cgroup usage, includes page cache). */
    override fun engineMemoryBytes(): Long? {
        val id = container?.containerId ?: return null
        val out = ProcessBuilder("docker", "stats", "--no-stream", "--format", "{{.MemUsage}}", id).start().inputStream.bufferedReader().readText().trim()
        val m = Regex("([0-9.]+)\\s*([KMG]i?B)").find(out) ?: return null
        val n = m.groupValues[1].toDouble()
        return (n * when (m.groupValues[2].uppercase()) { "KIB", "KB" -> 1024.0; "MIB", "MB" -> 1048576.0; else -> 1073741824.0 }).toLong()
    }

    override fun close() { container?.stop(); container = null }

    companion object { const val IMAGE = "postgres:16-alpine" }
}
