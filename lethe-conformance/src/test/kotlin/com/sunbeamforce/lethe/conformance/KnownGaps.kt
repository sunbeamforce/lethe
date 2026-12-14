// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.conformance

/** The PostgreSQL 17 features Lethe refuses on purpose (resource `pg17-known-gaps.txt`); empty unless the run uses the 17 profile. */
object KnownGaps {
    private val lines: List<List<String>> by lazy {
        if ((System.getProperty("lethe.postgres.version")?.substringBefore('.')?.toIntOrNull() ?: 16) < 17) emptyList()          // the 17 list applies to 17 and later
        else KnownGaps::class.java.getResourceAsStream("/pg17-known-gaps.txt")!!.bufferedReader().readLines().filter { it.isNotBlank() && !it.startsWith("#") }.map { it.split('|') }
    }
    fun statement(corpus: String, index: Int) = lines.any { it[0] == "statement" && it[1] == corpus && it[2] == index.toString() }
    fun input(type: String, value: String) = lines.any { it[0] == "input" && it[1] == type && it[2] == value }
}
