// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.sql

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The parser of each supported PostgreSQL major accepts what that major accepts and reports its own version in the tree. */
class Parser17Test {
    @Test fun eachMajorReportsItsVersion() {
        val v16 = (PgQuery.parse("select 1", 16) as ParseOutcome.Ok).value["version"]
        val v17 = (PgQuery.parse("select 1", 17) as ParseOutcome.Ok).value["version"]
        assertTrue((v16 as Json.Num).int in 160000..169999, "16 tree version: ${v16.int}")
        assertTrue((v17 as Json.Num).int in 170000..179999, "17 tree version: ${v17.int}")
    }

    @Test fun mergeReturningIsSeventeenOnly() {
        val sql = "merge into t using s on t.id = s.id when matched then update set v = s.v returning *"
        assertTrue(PgQuery.parse(sql, 16) is ParseOutcome.Failure, "16 must reject MERGE RETURNING")
        assertTrue(PgQuery.parse(sql, 17) is ParseOutcome.Ok, "17 must accept MERGE RETURNING")
    }
}
