// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

/**
 * The PostgreSQL release an engine behaves like: the [major] decides the parser, the settings catalogue and the version-specific rules (privileges, `MERGE`,
 * catalog columns, `EXPLAIN`); the [minor] is what `server_version` and `version()` report. One minor is pinned and verified per major (ADR 0019 follow-up,
 * working plan M8-release-and-after (not in this repository), "Minor versions").
 */
internal data class PostgresVersion(val major: Int, val minor: Int) {
    val text: String get() = "$major.$minor"
    /** `server_version_num`: 16.16 is 160016. */
    val num: Int get() = major * 10000 + minor
    val isAtLeast17: Boolean get() = major >= 17

    companion object {
        val V16 = PostgresVersion(16, 16)
        val V17 = PostgresVersion(17, 12)
        /** The versions this build knows. */
        val supported: List<PostgresVersion> = listOf(V16, V17)

        /** `16`, `17`, `16.16` or `17.12`; a bare major means the pinned minor. */
        fun parse(text: String): PostgresVersion {
            val parts = text.trim().split('.')
            val major = parts[0].toIntOrNull() ?: throw IllegalArgumentException("not a PostgreSQL version: $text")
            val pinned = supported.firstOrNull { it.major == major } ?: throw IllegalArgumentException("PostgreSQL $major is not supported (supported: ${supported.joinToString { it.major.toString() }})")
            return if (parts.size > 1) PostgresVersion(major, parts[1].toIntOrNull() ?: throw IllegalArgumentException("not a PostgreSQL version: $text")) else pinned
        }

        /** `-Dlethe.postgres.version` for the whole JVM, else 16. */
        val default: PostgresVersion get() = System.getProperty("lethe.postgres.version")?.let { parse(it) } ?: V16
    }
}
