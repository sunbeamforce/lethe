// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.conformance

import com.sunbeamforce.lethe.engine.types.NumericType
import org.junit.jupiter.api.Test
import java.util.Random

class NumericTypeConformanceTest {
    /**
     * Postgres 16's numeric_send writes a dscale of 0x20 for +/-Infinity (visible in the oracle's binary output); it carries no meaning
     * and clients ignore it for specials, so for infinities only the header words other than dscale are compared.
     */
    private fun normalised(r: TypeResult): TypeResult =
        if (r is TypeResult.Ok && (r.text == "Infinity" || r.text == "-Infinity")) r.copy(binaryHex = r.binaryHex.take(12)) else r

    private fun run(label: String, type: NumericType, sqlType: String, inputs: List<String>) {
        val cmp = Comparison(label)
        inputs.distinct().forEach { cmp.check(it, normalised(TypeOracle.run(sqlType, "numeric_send", it)), normalised(TypeOracle.ours(type, it))) }
        cmp.assertNoDifferences()
    }

    private val edge = listOf("0", "-0", "0.0", "0.00", "00012.5", "1", "-1", "1.5", "-1.5", "1.50", "1e3", "1.50e1", "1.5e-1", "1e-3", "1E+2", "123456789012345678901234567890", "0.000000000000000000000001", "123456789.123456789",
        "1e1000", "1e1001", "1e-1000", "1e-1001", "NaN", "nan", "Infinity", "-Infinity", "+Infinity", "inf", "-inf", "+inf", "-nan", "+nan", "  12.5  ", ".5", "5.", ".", "-", "+", "1e", "1e+", "e5", "1.2.3", "0x10", "1_000", "1_000.5", "1__0",
        "10000", "9999.99", "99999.99", "0.5", "-0.5", "0.4", "0.49999", "2.5", "-2.5", "1.005", "1.995", "999.995", "9999999999.99", "100000000.00", "99999999.995", "100000000", "0.001", "0.0005", "0.005", "0.0049", "123.456", "-123.456",
        "1e131071", "1e131072", "1e-16383", "1e-16384", "1e-20000", "1e200000", "1e10000000", "1e10000001", "0e999999999", "0.0e-20000", "1.5e131071", "0x", "0x_", "0b101", "0o17", "0B1_1", "-0x10", "0x1.5", "0xg", "1_000_000", "1_.5", "1._5", "_1", "1_", "1e_5", "1e5_", ".", "0.", ".0", "-.0", "1,5", "--1", "1 2", "", " ", "1e2.5", "0e5", "0.0e-5", "00.00", "1.0000000000000000000000000000001", "7e0", "12345678901234567890.12345678901234567890")

    private fun randoms(seed: Long, n: Int): List<String> {
        val r = Random(seed)
        return List(n) {
            val sb = StringBuilder()
            when (r.nextInt(4)) {
                0 -> { if (r.nextInt(4) == 0) sb.append('-'); repeat(1 + r.nextInt(20)) { sb.append(('0'.code + r.nextInt(10)).toChar()) }; if (r.nextBoolean()) { sb.append('.'); repeat(r.nextInt(14)) { sb.append(('0'.code + r.nextInt(10)).toChar()) } } }
                1 -> { repeat(1 + r.nextInt(6)) { sb.append(('0'.code + r.nextInt(10)).toChar()) }; sb.append('e').append(r.nextInt(80) - 40) }
                2 -> { repeat(r.nextInt(30)) { sb.append(('0'.code + r.nextInt(10)).toChar()) }; sb.append('.'); repeat(r.nextInt(30)) { sb.append(('0'.code + r.nextInt(10)).toChar()) } }
                else -> { val al = "0123456789.-+eE _x"; repeat(r.nextInt(10)) { sb.append(al[r.nextInt(al.length)]) } }
            }
            sb.toString()
        }
    }

    @Test fun unconstrained() = run("numeric", NumericType.UNCONSTRAINED, "numeric", edge + randoms(21, 3000))
    @Test fun numeric_10_2() = run("numeric(10,2)", NumericType(10, 2), "numeric(10,2)", edge + randoms(22, 3000))
    @Test fun numeric_5_0() = run("numeric(5,0)", NumericType(5, 0), "numeric(5,0)", edge + randoms(23, 2000))
    @Test fun numeric_3_3() = run("numeric(3,3)", NumericType(3, 3), "numeric(3,3)", edge + randoms(24, 2000))
    @Test fun numeric_30_15() = run("numeric(30,15)", NumericType(30, 15), "numeric(30,15)", edge + randoms(25, 2000))
}
