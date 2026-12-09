// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.bench

import org.junit.jupiter.api.Test

/** Prints the default collation of the real-Postgres candidates (supports ADR 0008). */
class LocaleProbeTest {
    @Test
    fun printCollations() {
        for (id in listOf("testcontainers-default", "zonky-default")) Candidates.byId(id).use { c ->
            c.start()
            c.createDatabase().use { db -> db.connect().use { conn ->
                conn.createStatement().use { st -> st.executeQuery("select datname, datcollate, datctype, pg_encoding_to_char(encoding) from pg_database where datname = current_database() or datname = 'template1' order by 1").use { rs ->
                    while (rs.next()) println("LOCALE $id ${rs.getString(1)} collate=${rs.getString(2)} ctype=${rs.getString(3)} encoding=${rs.getString(4)}") } }
            } }
        }
    }
}
