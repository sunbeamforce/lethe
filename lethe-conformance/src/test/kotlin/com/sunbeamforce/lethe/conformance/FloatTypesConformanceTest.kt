// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.conformance

import com.sunbeamforce.lethe.engine.types.Float4
import com.sunbeamforce.lethe.engine.types.Float8
import com.sunbeamforce.lethe.engine.types.PgType
import org.junit.jupiter.api.Test
import java.util.Random

class FloatTypesConformanceTest {
    private fun run(label: String, type: PgType, sqlType: String, sendFn: String, inputs: List<String>) {
        val cmp = Comparison(label)
        inputs.distinct().forEach { cmp.check(it, TypeOracle.run(sqlType, sendFn, it), TypeOracle.ours(type, it)) }
        cmp.assertNoDifferences()
    }

    private val edge = listOf("0", "-0", "+0", "1", "-1", "1.5", "0.1", "0.2", "0.30000000000000004", "1e15", "1e14", "1e16", "123456789012345", "1234567890123456", "12345678901234567", "0.0001", "0.00001", "0.000012345",
        "1e-4", "1e-5", "1e-6", "1e300", "1e308", "1e309", "-1e309", "4.9e-324", "5e-324", "1e-324", "2.2250738585072014e-308", "1.7976931348623157e308", "1.7976931348623159e308",
        "NaN", "nan", "NAN", "Infinity", "-Infinity", "+Infinity", "inf", "-inf", "+inf", "infinit", "  1.5  ", "1.", ".5", "-.5", "+.5", ".", "1e", "1e+", "e5", "1e5.5", "0x10", "0x1.8p1", "0X1F", "0x", "0x.8", "0x1p", "0xg", "-0x10", "0x1p-1075", "0x1p1024", "1_000", "1,5", "--1", "1 2", "",
        " ", "3.4028235e38", "3.4028236e38", "1e39", "1.4e-45", "1e-46", "1.17549435e-38", "16777216", "16777217", "9007199254740992", "9007199254740993", "2.5", "100", "1e2", "1E2", "5e-1",
        "0.1e1", "123456.789", "4503599627370496.5", "1.0000000000000002", "0.9999999999999999", "9.999999999999999e22", "1e23", "8.41e21", "5.0e-324", "2e-323")

    // Left out on purpose: "3.4028235677973366e38" is exactly halfway between FLT_MAX and 2^128; whether C's strtof rounds it up (error) or down is libc-dependent (macOS accepts it, IEEE ties-to-even does not).

    private fun randomDoubles(seed: Long, n: Int): List<String> {
        val r = Random(seed)
        return List(n) {
            when (r.nextInt(4)) {
                0 -> java.lang.Double.longBitsToDouble(r.nextLong()).let { if (it.isNaN() || it.isInfinite()) "1" else it.toString() }
                1 -> (r.nextDouble() * Math.pow(10.0, (r.nextInt(40) - 20).toDouble())).toString()
                2 -> String.format("%.${r.nextInt(17)}f", r.nextDouble() * Math.pow(10.0, r.nextInt(18).toDouble()))
                else -> (r.nextInt(2000000) - 1000000).toString() + "e" + (r.nextInt(60) - 30)
            }
        }
    }

    @Test fun doublePrecision() = run("double precision", Float8, "float8", "float8send", edge + randomDoubles(11, 3000))
    @Test fun real() = run("real", Float4, "float4", "float4send", edge + randomDoubles(12, 3000))
}
