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

    /**
     * The parser grammar this profile uses: PostgreSQL's own parser compiled per major (tools/wasm). Upstream libpg_query has no release for 18 and none at all for
     * 19; those two modules are built by tools/wasm/build-wasm.sh from the pinned 18-latest commit and, for 19, from the PostgreSQL 19.0 source (ADR 0026).
     */
    val parserMajor: Int get() = major

    companion object {
        val V16 = PostgresVersion(16, 16)
        val V17 = PostgresVersion(17, 12)
        val V18 = PostgresVersion(18, 7)
        val V19 = PostgresVersion(19, 0)
        /** The versions this build knows. */
        val supported: List<PostgresVersion> = listOf(V16, V17, V18, V19)

        /** `16`, `17`, `18`, `19`, or with a minor (`17.12`); a bare major means the pinned minor. */
        fun parse(text: String): PostgresVersion {
            val parts = text.trim().split('.')
            val major = parts[0].toIntOrNull() ?: throw IllegalArgumentException("not a PostgreSQL version: $text")
            val pinned = supported.firstOrNull { it.major == major } ?: throw IllegalArgumentException("PostgreSQL $major is not supported (supported: ${supported.joinToString { it.major.toString() }})")
            return if (parts.size > 1) PostgresVersion(major, parts[1].toIntOrNull() ?: throw IllegalArgumentException("not a PostgreSQL version: $text")) else pinned
        }

        /** Each profile artifact on the class path (`lethe-profile-pg16` to `pg19`: a jar with one resource naming its major), as (where, major). */
        private val profilesOnClassPath: List<Pair<String, String>> by lazy {
            PostgresVersion::class.java.classLoader.getResources("META-INF/lethe/postgres-version").toList().map { url ->
                val text = url.openStream().use { it.readBytes().toString(Charsets.UTF_8) }
                url.toString() to text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() && !it.startsWith("#") }.orEmpty()
            }
        }

        /** The rule of ADR 0025: the system property wins, then a profile artifact (two different ones are an error naming both), then the newest supported major. */
        internal fun choose(property: String?, profiles: List<Pair<String, String>>): PostgresVersion {
            if (property != null) return parse(property)
            val majors = profiles.map { it.second }.distinct()
            if (majors.size > 1) throw IllegalStateException("more than one Lethe PostgreSQL profile on the class path: " + profiles.joinToString { "${it.first} (PostgreSQL ${it.second})" } + "; keep one lethe-profile-pg* dependency")
            return majors.firstOrNull()?.let { parse(it) } ?: V19
        }

        /** What the JVM behaves as: `-Dlethe.postgres.version`, else the profile artifact on the class path, else the newest supported major (ADR 0025). */
        val default: PostgresVersion get() {
            val property = System.getProperty("lethe.postgres.version")
            val seen = lastChoice
            if (seen != null && seen.first == property) return seen.second          // read on hot paths: the answer only changes when the property does
            return choose(property, profilesOnClassPath).also { lastChoice = property to it }
        }
        @Volatile private var lastChoice: Pair<String?, PostgresVersion>? = null
    }
}
