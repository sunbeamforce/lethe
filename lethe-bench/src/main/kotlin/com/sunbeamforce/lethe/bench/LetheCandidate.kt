// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.bench

import com.sunbeamforce.lethe.server.LetheServer
import java.sql.DriverManager
import java.util.concurrent.atomic.AtomicInteger

/** Lethe itself: one in-process pgwire server; each benchmark database is a database of that server, created and cloned with CREATE DATABASE like on real Postgres. */
class LetheCandidate : Candidate {
    override val id = "lethe"
    override val supportsTemplates = true
    private var server: LetheServer? = null
    private val counter = AtomicInteger()

    override fun start() { if (server == null) server = LetheServer(); Class.forName("org.postgresql.Driver") }

    private fun url(db: String) = "jdbc:postgresql://127.0.0.1:${server!!.port}/$db"
    private fun admin(sql: String) = DriverManager.getConnection(url("postgres"), "postgres", "x").use { c -> c.createStatement().use { it.execute(sql) } }
    private fun database(name: String) = BenchDatabase(name, url(name), "postgres", "x", onClose = { runCatching { admin("drop database if exists \"$name\"") } })

    override fun createDatabase(): BenchDatabase { start(); val name = "bench_${counter.incrementAndGet()}"; admin("create database \"$name\""); return database(name) }
    override fun createDatabaseFromTemplate(template: BenchDatabase): BenchDatabase {
        start(); val name = "bench_${counter.incrementAndGet()}"; admin("create database \"$name\" template \"${template.name}\""); return database(name)
    }

    override fun describe() = mapOf("engine" to "Lethe", "transport" to "pgwire loopback, one server, many databases")
    override fun close() { server?.close(); server = null }
}
