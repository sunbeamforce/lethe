// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.conformance

import com.sunbeamforce.lethe.engine.types.CharType
import com.sunbeamforce.lethe.engine.types.LimitedText
import com.sunbeamforce.lethe.engine.types.PgException
import com.sunbeamforce.lethe.engine.types.VarcharType
import org.junit.jupiter.api.Test
import java.util.Random

class CharacterTypesConformanceTest {
    private val edge = listOf("", " ", "a", "ab", "abc", "abcd", "abc ", "abc   ", "abcd ", "abcd  x", "  abc", "a b c", "é", "éééé", "日本語日本語", "😀😀😀😀", "a😀b😀c", "\t", "abc\t", "a\nb", "abc\u0000", "x".repeat(100), "x".repeat(10) + " ".repeat(5))

    private fun randoms(seed: Long, n: Int): List<String> {
        val r = Random(seed); val alphabet = listOf("a", "b", " ", "é", "日", "😀", "\t", "Z", "0")
        return List(n) { (0 until r.nextInt(14)).joinToString("") { alphabet[r.nextInt(alphabet.size)] } }
    }

    private fun check(label: String, type: LimitedText, sqlType: String, outFn: String?, assignable: Boolean) {
        val cmp = Comparison(label)
        (edge + randoms(41, 2500)).distinct().forEach { cmp.check(it, TypeOracle.run(sqlType, "textsend".takeIf { sqlType.startsWith("varchar") } ?: "bpcharsend", it, outFn = outFn), TypeOracle.ours(type, it)) }
        cmp.assertNoDifferences()
        if (assignable) {
            // assignment semantics (INSERT): too-long values error unless the excess is only spaces
            val cmp2 = Comparison("$label (assignment)")
            (edge + randoms(42, 1500)).distinct().forEach { cmp2.check(it, TypeOracle.assign(sqlType, it, outFn), assignOurs(type, it)) }
            cmp2.assertNoDifferences()
        }
    }

    private fun assignOurs(type: LimitedText, input: String): TypeResult = try {
        val v = type.assign(com.sunbeamforce.lethe.engine.types.Text.parse(input, com.sunbeamforce.lethe.engine.types.Session.DEFAULT) as String)
        TypeResult.Ok(type.format(v, com.sunbeamforce.lethe.engine.types.Session.DEFAULT), "")
    } catch (e: PgException) { TypeResult.Err(e.sqlState, e.message ?: "") }

    @Test fun varchar_3() = check("varchar(3)", VarcharType(3), "varchar(3)", null, true)
    @Test fun varchar_10() = check("varchar(10)", VarcharType(10), "varchar(10)", null, true)
    @Test fun varchar_1() = check("varchar(1)", VarcharType(1), "varchar(1)", null, true)
    @Test fun varchar_unconstrained() = check("varchar", VarcharType(), "varchar", null, false)
    @Test fun char_3() = check("char(3)", CharType(3), "char(3)", "bpcharout", true)
    @Test fun char_1() = check("char(1)", CharType(1), "char(1)", "bpcharout", true)
    @Test fun char_10() = check("char(10)", CharType(10), "char(10)", "bpcharout", true)
    @Test fun bpchar_unconstrained() = check("bpchar", CharType(null), "bpchar", "bpcharout", false)
}
