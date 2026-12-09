// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.testkit

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class SplitterTest {
    @Test fun splitsPlainStatements() =
        assertEquals(listOf("select 1", "select 2"), Differential.split("select 1; -- c\nselect 2;"))

    @Test fun keepsSemicolonsInQuotesAndDollarBlocks() {
        val s = Differential.split("insert into t values ('a;b'); do \$\$ begin perform 1; end \$\$; select 'it''s';")
        assertEquals(3, s.size)
        assertEquals("insert into t values ('a;b')", s[0])
        assertEquals("do \$\$ begin perform 1; end \$\$", s[1])
        assertEquals("select 'it''s'", s[2])
    }

    @Test fun decimalsCompareByValueNotScale() {
        assertEquals(Differential.value(java.math.BigDecimal("2.0000")), Differential.value(java.math.BigDecimal("2")))
        assertEquals(Differential.value(java.math.BigDecimal("0.00")), Differential.value(java.math.BigDecimal("0")))
        org.junit.jupiter.api.Assertions.assertNotEquals(Differential.value(java.math.BigDecimal("0.33")), Differential.value(java.math.BigDecimal("0.333")))
    }

    @Test fun compareUsesErrorClassOnly() {
        assertEquals(null, Differential.compare(Outcome.Error("23505", "a"), Outcome.Error("23000", "b")))
        assertEquals("3: error class differs", Differential.compare(Outcome.Error("23505", ""), Outcome.Error("42P01", "")))
        assertEquals("1: oracle accepts, target rejects", Differential.compare(Outcome.Count(1), Outcome.Error("42601", "")))
    }
}
