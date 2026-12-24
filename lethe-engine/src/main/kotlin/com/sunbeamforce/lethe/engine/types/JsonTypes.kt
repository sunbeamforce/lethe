// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

import com.sunbeamforce.lethe.sql.Json
import com.sunbeamforce.lethe.sql.JsonReader

/** `json`: validated text kept exactly as written. `jsonb`: parsed and printed in Postgres's normal form (keys ordered by length then bytes, `": "` and `", "` separators). Operators come with M5. */
internal object JsonType : PgType(114, "json", -1) {
    override fun parse(input: String, session: Session): Any { validate(input); return input }
    override fun format(value: Any, session: Session) = value as String
    override fun encode(value: Any): ByteArray = (value as String).toByteArray(Charsets.UTF_8)
    override fun decode(bytes: ByteArray): Any = String(bytes, Charsets.UTF_8)
    internal fun validate(input: String): Json = try { JsonReader.parse(input) } catch (e: JsonReader.JsonDepthException) { throw PgException("54001", "stack depth limit exceeded").also { it.hint = "Increase the configuration parameter \"max_stack_depth\", after ensuring the platform's stack depth limit is adequate." } } catch (e: JsonReader.JsonException) { throw PgException(SqlState.INVALID_TEXT_REPRESENTATION, "invalid input syntax for type json").withDetail(e.message ?: "") }
}

/** A jsonb value: its normalised text, with Postgres's equality (1 equals 1.0) and ordering (object > array > boolean > number > string > null; longer arrays and bigger objects first). */
internal class JsonbValue(val text: String) : Comparable<JsonbValue> {
    public val json: Json by lazy { JsonReader.parse(text) }
    override fun toString() = text
    override fun compareTo(other: JsonbValue): Int = compareJson(json, other.json)
    override fun equals(other: Any?) = other is JsonbValue && compareTo(other) == 0
    override fun hashCode(): Int = canonical(json).hashCode()

    private fun rank(j: Json) = when (j) { Json.Null -> 0; is Json.Str -> 1; is Json.Num -> 2; is Json.Bool -> 3; is Json.Arr -> 4; is Json.Obj -> 5 }
    private fun keyOrder(a: String, b: String): Int { val x = a.toByteArray(Charsets.UTF_8); val y = b.toByteArray(Charsets.UTF_8); return if (x.size != y.size) x.size - y.size else java.util.Arrays.compareUnsigned(x, y) }
    private fun compareJson(a: Json, b: Json): Int {
        val ra = rank(a); val rb = rank(b)
        if (ra != rb) return ra.compareTo(rb)
        return when (a) {
            Json.Null -> 0
            is Json.Str -> TypeSupport.compareCodePoints(a.value, (b as Json.Str).value)
            is Json.Num -> java.math.BigDecimal(a.text).compareTo(java.math.BigDecimal((b as Json.Num).text))
            is Json.Bool -> a.value.compareTo((b as Json.Bool).value)
            is Json.Arr -> { val y = (b as Json.Arr).elements; if (a.elements.size != y.size) a.elements.size.compareTo(y.size) else { var c = 0; for (i in y.indices) { c = compareJson(a.elements[i], y[i]); if (c != 0) break }; c } }
            is Json.Obj -> {
                val x = a.fields.entries.sortedWith { p, q -> keyOrder(p.key, q.key) }; val y = (b as Json.Obj).fields.entries.sortedWith { p, q -> keyOrder(p.key, q.key) }
                if (x.size != y.size) x.size.compareTo(y.size) else { var c = 0; for (i in x.indices) { c = keyOrder(x[i].key, y[i].key); if (c == 0) c = compareJson(x[i].value, y[i].value); if (c != 0) break }; c }
            }
        }
    }
    private fun canonical(j: Json): String = when (j) {
        is Json.Num -> java.math.BigDecimal(j.text).let { if (it.signum() == 0) "0" else it.stripTrailingZeros().toPlainString() }
        is Json.Arr -> j.elements.joinToString(",", "[", "]") { canonical(it) }
        is Json.Obj -> j.fields.entries.sortedBy { it.key }.joinToString(",", "{", "}") { (k, v) -> "\"$k\":" + canonical(v) }
        else -> Jsonb.normalize(j)
    }
}

internal object Jsonb : PgType(3802, "jsonb", -1) {
    override fun parse(input: String, session: Session): Any = JsonbValue(normalize(JsonType.validate(input)))
    override fun format(value: Any, session: Session) = (value as JsonbValue).text
    /** `jsonb_send`: a version byte (1) followed by the text form. */
    override fun encode(value: Any): ByteArray = byteArrayOf(1) + (value as JsonbValue).text.toByteArray(Charsets.UTF_8)
    override fun decode(bytes: ByteArray): Any = JsonbValue(String(bytes, 1, bytes.size - 1, Charsets.UTF_8))

    internal fun normalize(j: Json): String { val sb = StringBuilder(); write(j, sb); return sb.toString() }

    private fun write(j: Json, sb: StringBuilder) {
        when (j) {
            is Json.Null -> sb.append("null")
            is Json.Bool -> sb.append(j.value)
            is Json.Num -> sb.append(NumericType.parseText(j.text).let { n -> (n as PgNumeric.Finite).value.toPlainString() })
            is Json.Str -> quote(j.value, sb)
            is Json.Arr -> { sb.append('['); j.elements.forEachIndexed { i, e -> if (i > 0) sb.append(", "); write(e, sb) }; sb.append(']') }
            is Json.Obj -> {
                val entries = LinkedHashMap<String, Json>(); for ((k, v) in j.fields) entries[k] = v        // a repeated key keeps its last value
                val sorted = entries.entries.sortedWith { a, b -> val x = a.key.toByteArray(Charsets.UTF_8); val y = b.key.toByteArray(Charsets.UTF_8); if (x.size != y.size) x.size - y.size else java.util.Arrays.compareUnsigned(x, y) }
                sb.append('{'); sorted.forEachIndexed { i, (k, v) -> if (i > 0) sb.append(", "); quote(k, sb); sb.append(": "); write(v, sb) }; sb.append('}')
            }
        }
    }

    private fun quote(s: String, sb: StringBuilder) {
        sb.append('"')
        for (c in s) when (c) { '"' -> sb.append("\\\""); '\\' -> sb.append("\\\\"); '\n' -> sb.append("\\n"); '\r' -> sb.append("\\r"); '\t' -> sb.append("\\t"); '\b' -> sb.append("\\b"); '\u000c' -> sb.append("\\f")
            else -> if (c < ' ') sb.append("\\u%04x".format(c.code)) else sb.append(c) }
        sb.append('"')
    }
}
