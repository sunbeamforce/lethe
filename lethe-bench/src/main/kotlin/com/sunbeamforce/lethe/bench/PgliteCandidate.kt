// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.bench

/**
 * pglite4j: real Postgres compiled to WASM, run in-process through Chicory. Reported limits to verify in the bake-off:
 * single connection per instance, 1 GB+ heap per instance, no template cloning.
 */
class PgliteCandidate : Candidate {
    override val id = "pglite4j"
    override val supportsTemplates = false

    override fun start() { Class.forName("io.roastedroot.pglite4j.jdbc.PgLiteDriver") }

    override fun createDatabase() = BenchDatabase("pglite", "jdbc:pglite:memory://", "postgres", "postgres")

    override fun describe() = mapOf("engine" to "pglite4j 0.0.3 (Postgres WASM via Chicory)", "url" to "jdbc:pglite:memory://")
    override fun close() {}
}
