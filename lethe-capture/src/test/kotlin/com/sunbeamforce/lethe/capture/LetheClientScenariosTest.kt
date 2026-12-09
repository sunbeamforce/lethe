// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.capture

import com.sunbeamforce.lethe.bench.Candidates
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Every real-client scenario (Hibernate, Flyway, Liquibase, pgjdbc metadata) must pass against Lethe itself: all 17 since M2.7 (DO blocks), M2.6 (jsonb) and M2.5 (arrays).
 */
class LetheClientScenariosTest {
    @Test fun inScopeScenariosPassOnLethe() {
        val failures = LinkedHashMap<String, String>()
        Candidates.byId("lethe").use { c ->
            c.start()
            for (s in scenarios) {
                val key = "${s.client}/${s.name}"
                val db = c.createDatabase()
                try { s.run(db); println("LETHECLIENT $key: ok") } catch (e: Throwable) { var r: Throwable = e; while (r.cause != null && r.cause !== r) r = r.cause!!; failures[key] = r.javaClass.simpleName + ": " + (r.message ?: "").lineSequence().first().take(150); println("LETHECLIENT $key: FAIL ${failures[key]}") }
                finally { runCatching { db.close() } }
            }
        }
        assertEquals(emptyMap<String, String>(), failures, "client scenarios failing on Lethe")
    }
}
