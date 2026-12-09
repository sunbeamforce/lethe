// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.bench

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import java.io.File

/**
 * Writes the table of configuration parameters Lethe knows (`-Dlethe.settings.export=<file>`): for every parameter of the oracle's `pg_settings` its name, type, unit, context,
 * minimum, maximum, allowed words and default. These are facts about the parameters; the descriptions and categories are left out. The result is committed as
 * `lethe-engine/src/main/resources/com/sunbeamforce/lethe/engine/settings.tsv`.
 */
@EnabledIfSystemProperty(named = "lethe.settings.export", matches = ".+")
class SettingsExportTest {
    @Test fun export() {
        val oracle = Candidates.byId(System.getProperty("lethe.oracle", "zonky-c")).also { it.start() }
        val out = StringBuilder("name\tvartype\tunit\tcontext\tmin_val\tmax_val\tenumvals\tboot_val\n")
        oracle.createDatabase().use { db ->
            db.connect().use { c ->
                c.createStatement().use { st ->
                    st.executeQuery("select name, vartype, coalesce(unit, ''), context, coalesce(min_val, ''), coalesce(max_val, ''), coalesce(array_to_string(enumvals, '|'), ''), coalesce(boot_val, '') from pg_settings order by name").use { rs ->
                        while (rs.next()) out.append((1..8).joinToString("\t") { rs.getString(it).replace("\t", " ").replace("\n", " ") }).append('\n')
                    }
                }
            }
        }
        File(System.getProperty("lethe.settings.export")).writeText(out.toString())
    }
}
