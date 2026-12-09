// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class TableLocksTest {
    /** The documented conflict table of PostgreSQL 16 (section "Table-level Locks"), row = requested mode, listing the modes it conflicts with. */
    private val documented = mapOf(
        "ACCESS SHARE" to listOf("ACCESS EXCLUSIVE"),
        "ROW SHARE" to listOf("EXCLUSIVE", "ACCESS EXCLUSIVE"),
        "ROW EXCLUSIVE" to listOf("SHARE", "SHARE ROW EXCLUSIVE", "EXCLUSIVE", "ACCESS EXCLUSIVE"),
        "SHARE UPDATE EXCLUSIVE" to listOf("SHARE UPDATE EXCLUSIVE", "SHARE", "SHARE ROW EXCLUSIVE", "EXCLUSIVE", "ACCESS EXCLUSIVE"),
        "SHARE" to listOf("ROW EXCLUSIVE", "SHARE UPDATE EXCLUSIVE", "SHARE ROW EXCLUSIVE", "EXCLUSIVE", "ACCESS EXCLUSIVE"),
        "SHARE ROW EXCLUSIVE" to listOf("ROW EXCLUSIVE", "SHARE UPDATE EXCLUSIVE", "SHARE", "SHARE ROW EXCLUSIVE", "EXCLUSIVE", "ACCESS EXCLUSIVE"),
        "EXCLUSIVE" to listOf("ROW SHARE", "ROW EXCLUSIVE", "SHARE UPDATE EXCLUSIVE", "SHARE", "SHARE ROW EXCLUSIVE", "EXCLUSIVE", "ACCESS EXCLUSIVE"),
        "ACCESS EXCLUSIVE" to LockMode.values().map { it.sqlName },
    )

    @Test fun conflictMatrixIsTheDocumentedOne() {
        for (a in LockMode.values()) {
            val got = LockMode.values().filter { a.conflictsWith(it) }.map { it.sqlName }.toSet()
            assertEquals(documented.getValue(a.sqlName).toSet(), got, a.sqlName)
            for (b in LockMode.values()) assertEquals(a.conflictsWith(b), b.conflictsWith(a), "${a.sqlName} vs ${b.sqlName} must be symmetric")
        }
    }
}
