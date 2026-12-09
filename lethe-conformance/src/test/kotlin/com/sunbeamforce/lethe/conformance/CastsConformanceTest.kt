// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.conformance

import com.sunbeamforce.lethe.engine.types.Bool
import com.sunbeamforce.lethe.engine.types.Casts
import com.sunbeamforce.lethe.engine.types.Float4
import com.sunbeamforce.lethe.engine.types.Float8
import com.sunbeamforce.lethe.engine.types.Int2
import com.sunbeamforce.lethe.engine.types.Int4
import com.sunbeamforce.lethe.engine.types.Int8
import com.sunbeamforce.lethe.engine.types.NumericType
import com.sunbeamforce.lethe.engine.types.PgException
import com.sunbeamforce.lethe.engine.types.PgType
import com.sunbeamforce.lethe.engine.types.Session
import com.sunbeamforce.lethe.engine.types.Text
import org.junit.jupiter.api.Test
import java.util.Random

class CastsConformanceTest {
    private class T(val sql: String, val type: PgType, val send: String, val out: String? = null)
    private val int2 = T("int2", Int2, "int2send"); private val int4 = T("int4", Int4, "int4send"); private val int8 = T("int8", Int8, "int8send")
    private val f4 = T("float4", Float4, "float4send"); private val f8 = T("float8", Float8, "float8send")
    private val num = T("numeric", NumericType.UNCONSTRAINED, "numeric_send"); private val num52 = T("numeric(5,2)", NumericType(5, 2), "numeric_send")
    private val num100 = T("numeric(10,0)", NumericType(10, 0), "numeric_send")
    private val bool = T("bool", Bool, "boolsend", "boolout"); private val text = T("text", Text, "textsend")

    private val ints = listOf("0", "1", "-1", "127", "128", "-128", "32767", "32768", "-32768", "-32769", "65535", "2147483647", "2147483648", "-2147483648", "-2147483649", "9223372036854775807", "-9223372036854775808", "16777217", "9007199254740993", "12345")
    private val floats = listOf("0", "-0", "0.5", "1.5", "2.5", "-0.5", "-1.5", "-2.5", "0.49999999999999994", "1e10", "1e19", "9.2233720368547758e18", "-9.2233720368547758e18", "9.3e18", "2147483647.4", "2147483647.5", "2147483648", "-2147483648.5", "-2147483649", "32767.4", "32767.5", "32768", "-32768.5", "NaN", "Infinity", "-Infinity", "1e-50", "1e-40", "1.17549435e-38", "3.4028235e38", "3.5e38", "1e39", "1e300", "0.1", "0.3", "1.0000000000000002", "123456789.123456789", "1e15", "1.5e-7", "3.14159265358979", "100", "1e20", "1e-5")
    private val numerics = listOf("0", "0.00", "1", "-1", "1.5", "-1.5", "2.5", "-2.5", "0.5", "-0.5", "0.4999", "99999999.99", "123.456", "999.995", "-999.995", "1000", "100000", "2147483647.5", "2147483648", "9223372036854775807", "9223372036854775807.5", "9223372036854775808", "-9223372036854775808.5", "1e30", "1e-30", "123456789012345678901234567890.12345", "NaN", "Infinity", "-Infinity", "3.4028235e38", "3.5e38", "1e400", "0.1", "12345678.12345678", "0.000001", "9999999999", "10000000000")
    private val bools = listOf("t", "f", "true", "false", "yes", "no", "1", "0", "on", "off")
    private val texts = listOf("1", "-1", "1.5", "abc", "true", "t", "  12  ", "NaN", "0x10", "1e3", "")

    private fun run(from: T, to: T, inputs: List<String>) {
        val cmp = Comparison("${from.sql} -> ${to.sql}")
        inputs.distinct().forEach { input ->
            val expected = TypeOracle.cast(from.sql, to.sql, to.send, input, to.out)
            val actual = try {
                val src = from.type.parse(input, Session.DEFAULT)
                val v = Casts.cast(src, from.type, to.type, Session.DEFAULT) ?: error("unexpected NULL cast result")
                TypeResult.Ok(if (to.type === Bool) (if (v as Boolean) "t" else "f").takeIf { to.out != null } ?: to.type.format(v) else to.type.format(v), to.type.encode(v).joinToString("") { "%02x".format(it) })
            } catch (e: PgException) { TypeResult.Err(e.sqlState, e.message ?: "") }
            // a failure of the source's own input (e.g. 'abc'::int4) is the same error on both sides, so it still compares
            cmp.check(input, expected, actual)
        }
        cmp.assertNoDifferences()
    }

    private fun randomInts(seed: Long) = Random(seed).let { r -> List(300) { (r.nextLong() shr r.nextInt(64)).toString() } }
    private fun randomFloats(seed: Long) = Random(seed).let { r -> List(300) { (if (r.nextBoolean()) "-" else "") + r.nextInt(100000) + "." + r.nextInt(1000) + (if (r.nextInt(3) == 0) "e" + (r.nextInt(50) - 20) else "") } }

    @Test fun integerMatrix() { for (f in listOf(int2, int4, int8)) for (t in listOf(int2, int4, int8, f4, f8, num, num52, num100, text)) if (f !== t) run(f, t, ints + randomInts(61)) }
    @Test fun floatMatrix() { for (f in listOf(f4, f8)) for (t in listOf(int2, int4, int8, f4, f8, num, num52, num100, text)) if (f !== t) run(f, t, floats + randomFloats(62)) }
    @Test fun numericMatrix() { for (t in listOf(int2, int4, int8, f4, f8, num52, num100, text)) run(num, t, numerics + randomFloats(63)) }
    @Test fun boolMatrix() { run(bool, int4, bools); run(bool, text, bools); run(int4, bool, ints); run(text, bool, bools + texts) }
    @Test fun textToNumbers() { for (t in listOf(int2, int4, int8, f4, f8, num, num52)) run(text, t, ints + floats.take(15) + texts) }
}
