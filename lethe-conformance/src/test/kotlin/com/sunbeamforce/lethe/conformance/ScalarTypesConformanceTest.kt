// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.conformance

import com.sunbeamforce.lethe.engine.types.Bool
import com.sunbeamforce.lethe.engine.types.Bytea
import com.sunbeamforce.lethe.engine.types.Int2
import com.sunbeamforce.lethe.engine.types.Int4
import com.sunbeamforce.lethe.engine.types.Int8
import com.sunbeamforce.lethe.engine.types.PgType
import com.sunbeamforce.lethe.engine.types.Text
import com.sunbeamforce.lethe.engine.types.Uuid
import org.junit.jupiter.api.Test
import java.util.Random

/** Differential tests of the simple scalar types against real Postgres 16: curated edge cases plus seeded random inputs. */
class ScalarTypesConformanceTest {
    /** Random string over the code points of [alphabet] (never splits a surrogate pair). */
    private fun randomString(r: Random, alphabet: String, maxLen: Int): String {
        val cps = alphabet.codePoints().toArray()
        return buildString { repeat(r.nextInt(maxLen + 1)) { appendCodePoint(cps[r.nextInt(cps.size)]) } }
    }

    private fun run(label: String, type: PgType, sqlType: String, sendFn: String, inputs: List<String>, outFn: String? = null) {
        val cmp = Comparison(label)
        inputs.distinct().forEach { cmp.check(it, TypeOracle.run(sqlType, sendFn, it, outFn = outFn), TypeOracle.ours(type, it)) }
        cmp.assertNoDifferences()
    }

    private val intEdge = listOf("0", "1", "-1", " 12 ", "+5", "-0", "00012", "2147483647", "2147483648", "-2147483648", "-2147483649", "32767", "32768", "-32768", "-32769",
        "9223372036854775807", "9223372036854775808", "-9223372036854775808", "-9223372036854775809", "99999999999999999999999", "abc", "", " ", "1.5", "1e3", "0x10", "0X1f", "0o17", "0b101",
        "1_000", "1__0", "_1", "1_", "0x_1", "٣", "--1", "+-1", "1 2", "12abc", "\t7\n", "0x", "0b2", "+", "-", "0x7FFFFFFF", "0x80000000", "0b1111111111111111111111111111111", "0xFFFFFFFFFFFFFFFF")

    private val intAlphabet = "0123456789+- ._xXoObBeEfFabc"

    @Test fun smallint() = run("smallint", Int2, "int2", "int2send", intEdge + randoms(1, intAlphabet, 9, 1500))
    @Test fun integer() = run("integer", Int4, "int4", "int4send", intEdge + randoms(2, intAlphabet, 12, 1500))
    @Test fun bigint() = run("bigint", Int8, "int8", "int8send", intEdge + randoms(3, intAlphabet, 22, 1500))

    private fun randoms(seed: Long, alphabet: String, maxLen: Int, n: Int): List<String> { val r = Random(seed); return List(n) { randomString(r, alphabet, maxLen) } }

    @Test fun boolean() = run("boolean", Bool, "bool", "boolsend", outFn = "boolout", inputs =
        listOf("t", "true", "TRUE", "tr", "tru", "truee", "f", "false", "fa", "y", "yes", "ye", "n", "no", "on", "of", "off", "o", "1", "0", "2", "", " ", " t ", "tt", "ofx", "O", "OFF", "yEs", "-1", "t\n")
            + randoms(4, "tfynoTFYNO01 eslu", 6, 1500))

    @Test fun text() = run("text", Text, "text", "textsend", listOf("", "a", "héllo", "বাংলা", "emoji 😀", "line\nbreak", "tab\t", "  padded  ", "quote'\"", "back\\slash") + randoms(5, "abcéß বাং😀 '\\\n", 12, 500))

    @Test fun bytea() = run("bytea", Bytea, "bytea", "byteasend",
        listOf("", "\\x", "\\x00", "\\xDEADbeef", "\\xdead beef", "\\xabc", "\\xzz", "abc", "\\101", "\\\\", "\\", "\\400", "\\18", "a\\\\b", "\\x4142 43", "\\X41", "x41", "é", "\\377", "\\0", "\\000", "\\78")
            + randoms(6, "0123456789abcdefABCDEF\\x ", 10, 1500) + randoms(7, "01234567\\ab", 8, 1000))

    @Test fun uuid() = run("uuid", Uuid, "uuid", "uuid_send",
        listOf("00000000-0000-0000-0000-000000000000", "A0EEBC99-9C0B-4EF8-BB6D-6BB9BD380A11", "{a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11}", "a0eebc999c0b4ef8bb6d6bb9bd380a11", "a0ee-bc99-9c0b-4ef8-bb6d-6bb9-bd38-0a11",
            "a0eebc99-9c0b4ef8-bb6d6bb9-bd380a11", "-a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11", "a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11-", "{a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11", "a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a1",
            "a0eebc99--9c0b-4ef8-bb6d-6bb9bd380a11", "g0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11", "", " ", "a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11 ", "a0e-ebc99-9c0b-4ef8-bb6d-6bb9bd380a11")
            + List(300) { i -> val r = Random(100L + i); val hex = (1..32).map { "0123456789abcdef"[r.nextInt(16)] }.joinToString(""); when (r.nextInt(5)) { 0 -> hex; 1 -> "{" + hex + "}"; 2 -> hex.chunked(4).joinToString("-"); 3 -> hex.chunked(8).joinToString("-"); else -> hex.substring(0, 8) + "-" + hex.substring(8, 12) + "-" + hex.substring(12, 16) + "-" + hex.substring(16, 20) + "-" + hex.substring(20) } }
            + randoms(8, "0123456789abcdef-{} ", 40, 800))
}
