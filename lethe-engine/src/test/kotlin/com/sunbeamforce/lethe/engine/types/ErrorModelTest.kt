// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ErrorModelTest {
    @Test fun everyDeclaredSqlStateIsWellFormed() {
        val codes = SqlState::class.java.declaredFields.filter { it.type == String::class.java && java.lang.reflect.Modifier.isStatic(it.modifiers) }.map { it.get(null) as String }
        assertTrue(codes.size >= 13)
        codes.forEach { assertTrue(SqlState.isValid(it), it) }
        assertEquals(codes.size, codes.toSet().size, "duplicate codes")
    }

    @Test fun malformedCodesAreRejected() {
        assertFalse(SqlState.isValid("2200")); assertFalse(SqlState.isValid("22p02")); assertFalse(SqlState.isValid("22 03"))
        assertThrows(IllegalArgumentException::class.java) { PgException("bad", "x") }
    }

    @Test fun errorFieldsFollowTheWireProtocol() {
        val e = assertThrows(PgException::class.java) { Int4.parse("abc") }
        assertEquals("22", e.errorClass)
        assertEquals(mapOf('S' to "ERROR", 'V' to "ERROR", 'C' to "22P02", 'M' to "invalid input syntax for type integer: \"abc\""), e.errorFields())
    }

    @Test fun unsupportedSyntaxIsDistinguishableFromInvalid() {
        assertEquals(SqlState.FEATURE_NOT_SUPPORTED, assertThrows(PgException::class.java) { Timestamptz.parse("2026-12-04 12:00:00 PST") }.sqlState)
        assertEquals(SqlState.INVALID_DATETIME_FORMAT, assertThrows(PgException::class.java) { Interval.parse("1 foo") }.sqlState)
    }
}
