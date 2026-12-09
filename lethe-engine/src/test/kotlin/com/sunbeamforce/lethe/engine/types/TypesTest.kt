// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.util.UUID

/** Pure unit tests of the codecs (no oracle): round trips and the documented error codes. Behaviour against Postgres is in lethe-conformance. */
class TypesTest {
    @Test fun integersRoundTripTextAndBinary() {
        for (v in listOf(Short.MIN_VALUE, -1, 0, 1, Short.MAX_VALUE)) {
            val s = v.toShort(); assertEquals(s, Int2.decode(Int2.encode(s))); assertEquals(s, Int2.parse(Int2.format(s)))
        }
        for (v in listOf(Int.MIN_VALUE, -1, 0, 7, Int.MAX_VALUE)) { assertEquals(v, Int4.decode(Int4.encode(v))); assertEquals(v, Int4.parse(Int4.format(v))) }
        for (v in listOf(Long.MIN_VALUE, -1L, 0L, 42L, Long.MAX_VALUE)) { assertEquals(v, Int8.decode(Int8.encode(v))); assertEquals(v, Int8.parse(Int8.format(v))) }
    }

    @Test fun integerErrorCodes() {
        assertEquals("22003", assertThrows(PgException::class.java) { Int4.parse("2147483648") }.sqlState)
        assertEquals("22003", assertThrows(PgException::class.java) { Int2.parse("60177xcf2") }.sqlState)   // overflow wins over trailing garbage
        assertEquals("22P02", assertThrows(PgException::class.java) { Int4.parse("12abc") }.sqlState)
        assertEquals(1.toShort(), Int2.parse("0x_1"))
    }

    @Test fun booleanAndUuidAndBytea() {
        assertEquals(true, Bool.parse("Tr")); assertEquals(false, Bool.parse(" of ")); assertEquals("t", Bool.format(true))
        val u = Uuid.parse("{A0EEBC99-9C0B-4EF8-BB6D-6BB9BD380A11}") as UUID
        assertEquals("a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11", Uuid.format(u)); assertEquals(u, Uuid.decode(Uuid.encode(u)))
        assertEquals("22P02", assertThrows(PgException::class.java) { Uuid.parse("a0eebc99--9c0b-4ef8-bb6d-6bb9bd380a11") }.sqlState)
        assertArrayEquals(byteArrayOf(0x41, 0x42), Bytea.parse("\\x4142") as ByteArray)
        assertArrayEquals(byteArrayOf(0x41, '\\'.code.toByte()), Bytea.parse("\\101\\\\") as ByteArray)
        assertEquals("\\xdead", Bytea.format(byteArrayOf(0xde.toByte(), 0xad.toByte())))
    }

    @Test fun textRejectsNul() {
        assertEquals("22021", assertThrows(PgException::class.java) { Text.parse("a\u0000b") }.sqlState)
        assertEquals("বাংলা", Text.decode(Text.encode("বাংলা")))
    }
}
