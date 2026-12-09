// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.conformance

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfSystemProperty

/** Probe (prints, asserts nothing): which exponents does Postgres print in plain versus scientific notation for float4 and float8? */
@EnabledIfSystemProperty(named = "lethe.probe", matches = ".+") // opt-in: prints, asserts nothing
class FloatFormatProbeTest {
    @Test fun probe() {
        for ((t, send) in listOf("float4" to "float4send", "float8" to "float8send")) {
            val sb = StringBuilder()
            for (digits in listOf("1", "12345", "123456789")) for (e in -8..20) {
                val input = digits + "e" + e
                val r = TypeOracle.run(t, send, input)
                sb.append("$input=>${(r as? TypeResult.Ok)?.text ?: "ERR"} | ")
            }
            println("PROBE $t: $sb")
        }
    }
}
