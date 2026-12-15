// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import com.sunbeamforce.lethe.sql.Json
import java.math.BigDecimal
import java.math.MathContext

/** Documented functions that are used rarely enough to have been left for later: the degree trigonometry, `erf`, a few string, array, JSON and system functions. */
internal object LongTailFunctions {
    private val RAD = Math.PI / 180.0
    private val sin30 = Math.sin(30 * RAD)
    private val oneMinusCos60 = 1.0 - Math.cos(60 * RAD)

    // the degree functions are written so that the exact angles give exact results (sind(30) = 0.5, cosd(60) = 0.5, tand(45) = 1), as PostgreSQL does
    private fun sind0to30(x: Double) = Math.sin(x * RAD) / sin30 / 2.0
    private fun cosd0to60(x: Double) = 1.0 - ((1.0 - Math.cos(x * RAD)) / oneMinusCos60) / 2.0
    private fun sindQ1(x: Double) = if (x <= 30.0) sind0to30(x) else cosd0to60(90.0 - x)
    private fun cosdQ1(x: Double) = if (x <= 60.0) cosd0to60(x) else sind0to30(90.0 - x)
    private fun checkAngle(x: Double) { if (x.isNaN()) return; if (x.isInfinite()) throw PgException("22003", "input is out of range") }
    private fun sind(x0: Double): Double {
        if (x0.isNaN()) return x0; checkAngle(x0)
        var x = x0 % 360.0; var sign = 1.0
        if (x < 0) { x = -x; sign = -sign }
        if (x > 180) { x = 360 - x; sign = -sign }
        if (x > 90) x = 180 - x
        return sign * sindQ1(x)
    }
    private fun cosd(x0: Double): Double {
        if (x0.isNaN()) return x0; checkAngle(x0)
        var x = x0 % 360.0; var sign = 1.0
        if (x < 0) x = -x
        if (x > 180) x = 360 - x
        if (x > 90) { x = 180 - x; sign = -sign }
        return sign * cosdQ1(x)
    }
    private val tan45 = sindQ1(45.0) / cosdQ1(45.0)
    private val cot45 = cosdQ1(45.0) / sindQ1(45.0)
    private fun tand(x: Double): Double { val c = cosd(x); if (c == 0.0) throw PgException("22003", "value out of range: overflow"); return (sind(x) / c) / tan45 }
    private fun cotd(x: Double): Double { val s = sind(x); if (s == 0.0) throw PgException("22003", "value out of range: overflow"); return (cosd(x) / s) / cot45 }
    private fun gamma(x: Double): Double {
        if (x.isNaN()) return x
        if (x == Math.floor(x)) { if (x <= 0) throw PgException("22003", "value out of range: overflow"); if (x > 171) throw PgException("22003", "value out of range: overflow"); var r = 1.0; var i = 2.0; while (i < x) { r *= i; i += 1.0 }; return r }
        if (x < 0.5) return Math.PI / (Math.sin(Math.PI * x) * gamma(1 - x))
        return Math.exp(lgamma(x))
    }
    private fun lgamma(x: Double): Double {
        if (x.isNaN()) return x
        if (x <= 0 && x == Math.floor(x)) throw PgException("22003", "value out of range: overflow")
        if (x == Math.floor(x) && x <= 171) return Math.log(gamma(x))          // exact factorials for whole numbers
        if (x < 0.5) return Math.log(Math.PI / Math.abs(Math.sin(Math.PI * x))) - lgamma(1 - x)
        // Lanczos approximation (g = 7, 9 terms), accurate to about 1e-15
        val c = doubleArrayOf(0.99999999999980993, 676.5203681218851, -1259.1392167224028, 771.32342877765313, -176.61502916214059, 12.507343278686905, -0.13857109526572012, 9.9843695780195716e-6, 1.5056327351493116e-7)
        val xx = x - 1; var s = c[0]; for (i in 1 until 9) s += c[i] / (xx + i)
        val t = xx + 7.5
        return 0.5 * Math.log(2 * Math.PI) + (xx + 0.5) * Math.log(t) - t + Math.log(s)
    }
    private val asinHalf = Math.asin(0.5)
    private val acosHalf = Math.acos(0.5)
    private val atanOne = Math.atan(1.0)
    private fun asind(x: Double): Double { if (x < -1 || x > 1) throw PgException("22003", "input is out of range"); return (Math.asin(x) * 30.0) / asinHalf }
    private fun acosd(x: Double): Double { if (x < -1 || x > 1) throw PgException("22003", "input is out of range"); return if (x <= 0.5) 90.0 - asind(x) else (Math.acos(x) * 60.0) / acosHalf }

    /** The error function: a series in high precision for moderate arguments, the continued fraction of erfc beyond. */
    private fun erf(x: Double): Double = if (x.isNaN()) x else if (Math.abs(x) > 6.0) Math.signum(x) else erfSeries(x).toDouble()
    private fun erfSeries(x: Double): BigDecimal {
        val mc = MathContext(60)
        val bx = BigDecimal(x); val x2 = bx.multiply(bx, mc)
        var term = bx; var sum = bx; var n = 0
        while (true) {
            n++
            term = term.multiply(x2, mc).negate().divide(BigDecimal(n), mc)
            val add = term.divide(BigDecimal(2 * n + 1), mc)
            sum = sum.add(add, mc)
            if (add.abs() < BigDecimal("1e-45")) break
        }
        return sum.multiply(BigDecimal("1.1283791670955125738961589031215451716881012586579977136881714434212849"), mc)
    }
    private fun erfc(x: Double): Double {
        if (x.isNaN()) return x
        if (x < -6.0) return 2.0
        if (x <= 6.0) return BigDecimal.ONE.subtract(erfSeries(x), MathContext(60)).toDouble()
        // continued fraction: erfc(x) = exp(-x^2) / (x sqrt(pi)) * 1 / (1 + 1/(2x^2) / (1 + 2/(2x^2) / (1 + ...)))
        var f = 0.0
        for (k in 60 downTo 1) f = k / 2.0 / (x + f)
        return Math.exp(-x * x) / (Math.sqrt(Math.PI) * (x + f))
    }

    private fun unistr(s: String): String {
        val sb = StringBuilder(); var i = 0
        fun bad(): Nothing = throw PgException("22025", "invalid Unicode escape")
        fun isHex(h: String) = h.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        while (i < s.length) {
            val c = s[i]
            if (c != '\\') { sb.append(c); i++; continue }
            if (i + 1 >= s.length) bad()
            when (s[i + 1]) {
                '\\' -> { sb.append('\\'); i += 2 }
                '+' -> { val h = s.substring(i + 2, minOf(s.length, i + 8)); if (h.length < 6 || !isHex(h)) bad(); val cp = h.toInt(16); if (cp > 0x10FFFF) bad(); sb.appendCodePoint(cp); i += 8 }
                'u' -> { val h = s.substring(i + 2, minOf(s.length, i + 6)); if (h.length < 4 || !isHex(h)) bad(); sb.append(h.toInt(16).toChar()); i += 6 }
                'U' -> { val h = s.substring(i + 2, minOf(s.length, i + 10)); if (h.length < 8 || !isHex(h)) bad(); val cp = h.toLong(16); if (cp > 0x10FFFF) bad(); sb.appendCodePoint(cp.toInt()); i += 10 }
                else -> { val h = s.substring(i + 1, minOf(s.length, i + 5)); if (h.length < 4 || !isHex(h)) bad(); sb.append(h.toInt(16).toChar()); i += 5 }
            }
        }
        // surrogate pairs written as two escapes become one code point; a surrogate left alone is not a character
        val out = sb.toString()
        var k = 0
        while (k < out.length) {
            val ch = out[k]
            if (Character.isHighSurrogate(ch) && k + 1 < out.length && Character.isLowSurrogate(out[k + 1])) k += 2
            else if (Character.isSurrogate(ch)) bad()
            else k++
        }
        return out
    }

    private fun parseIdent(s: String, strict: Boolean): List<String> {
        val out = ArrayList<String>(); var i = 0
        fun invalid(): Nothing = throw PgException("22023", "string is not a valid identifier: \"$s\"")
        fun skipWs() { while (i < s.length && s[i].isWhitespace()) i++ }
        skipWs()
        while (true) {
            if (i >= s.length) invalid()
            if (s[i] == '"') {
                val sb = StringBuilder(); i++
                while (true) { if (i >= s.length) invalid(); if (s[i] == '"') { if (i + 1 < s.length && s[i + 1] == '"') { sb.append('"'); i += 2 } else { i++; break } } else { sb.append(s[i]); i++ } }
                if (sb.isEmpty()) throw PgException("22023", "string is not a valid identifier: \"$s\"").also { it.detail = "Quoted identifier must not be empty." }
                out += sb.toString()
            } else {
                val st = i
                while (i < s.length && (s[i].isLetterOrDigit() || s[i] == '_' || s[i] == '$' || s[i].code >= 0x80)) i++
                if (i == st || s[st].isDigit() || s[st] == '$') invalid()
                out += s.substring(st, i).lowercase()
            }
            skipWs()
            if (i < s.length && s[i] == '.') { i++; skipWs(); continue }
            break
        }
        if (i < s.length && strict) invalid()
        return out
    }

    fun call(a: Analyzer, name: String, args: List<Bound>): Bound? {
        fun noFn(): Nothing = throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")
        fun arity(vararg n: Int) { if (args.size !in n) noFn() }
        fun f8(i: Int) = a.coerce(args[i], Float8)
        fun text(i: Int) = a.coerce(args[i], Text)
        fun double(f: (Double) -> Double): Bound { arity(1); return BCall(Float8, listOf(f8(0)), true, name) { v, _ -> f(v[0] as Double) } }
        return when (name) {
            "sind" -> double(::sind); "cosd" -> double(::cosd); "tand" -> double(::tand); "cotd" -> double(::cotd)
            "asind" -> double(::asind); "acosd" -> double(::acosd)
            "atand" -> double { Math.atan(it) * 45.0 / atanOne }
            "atan2d" -> { arity(2); BCall(Float8, listOf(f8(0), f8(1)), true, name) { v, _ -> Math.atan2(v[0] as Double, v[1] as Double) * 45.0 / atanOne } }
            "erf" -> double(::erf); "erfc" -> double(::erfc)
            "unistr" -> { arity(1); BCall(Text, listOf(text(0)), true, name) { v, _ -> unistr(v[0] as String) } }
            "parse_ident" -> { arity(1, 2); BCall(ArrayType(Text), listOf(text(0)) + (if (args.size == 2) listOf(a.coerce(args[1], Bool)) else emptyList()), true, name) { v, _ -> parseIdent(v[0] as String, v.getOrNull(1) as Boolean? ?: true) } }
            "getdatabaseencoding" -> { arity(0); BCall(Text, emptyList(), true, name) { _, _ -> "UTF8" } }
            "system_user" -> { arity(0); BCall(Text, emptyList(), true, name) { _, _ -> null } }
            "is_normalized" -> { arity(1, 2); BCall(Bool, listOf(text(0)) + (if (args.size == 2) listOf(text(1)) else emptyList()), true, name) { v, _ ->
                val form = when ((v.getOrNull(1) as String? ?: "NFC").uppercase()) { "NFC" -> java.text.Normalizer.Form.NFC; "NFD" -> java.text.Normalizer.Form.NFD; "NFKC" -> java.text.Normalizer.Form.NFKC; "NFKD" -> java.text.Normalizer.Form.NFKD
                    else -> throw PgException("22023", "invalid normalization form: ${v[1]}") }
                java.text.Normalizer.isNormalized(v[0] as String, form) } }
            "bit_count" -> if (args.size == 1 && args[0].type === Bytea) BCall(Int8, listOf(args[0]), true, name) { v, _ -> (v[0] as ByteArray).sumOf { Integer.bitCount(it.toInt() and 0xFF).toLong() } } else null
            "array_shuffle" -> { arity(1); val t = args[0].type as? ArrayType ?: noFn(); BCall(t, listOf(args[0]), true, name) { v, _ -> (v[0] as List<*>).shuffled() } }
            "array_sample" -> { arity(2); val t = args[0].type as? ArrayType ?: noFn(); BCall(t, listOf(args[0], a.coerce(args[1], Int4)), true, name) { v, _ ->
                val l = v[0] as List<*>; val n = v[1] as Int
                if (n < 0) throw PgException("2202E", "sample size must be between 0 and ${l.size}")
                if (n > l.size) throw PgException("2202E", "sample size must be between 0 and ${l.size}")
                l.shuffled().take(n) } }
            "date_add", "date_subtract" -> { arity(2); val sign = if (name == "date_add") "+" else "-"
                if (args[0].type !== Timestamptz || args[1].type !== Interval) noFn()
                a.binary(sign, args[0], args[1]) }
            "pg_wal_lsn_diff" -> { arity(2); BCall(NumericType.UNCONSTRAINED, listOf(a.coerce(args[0], PgLsn), a.coerce(args[1], PgLsn)), true, name) { v, _ ->
                PgNumeric.Finite(java.math.BigInteger((v[0] as PgU64).v.toULong().toString()).subtract(java.math.BigInteger((v[1] as PgU64).v.toULong().toString())).let { BigDecimal(it) }) } }
            "uuid_extract_version" -> if (PostgresVersion.default.major < 17) null else { arity(1); BCall(Int2, listOf(a.coerce(args[0], Uuid)), true, name) { v, _ ->
                val u = v[0] as java.util.UUID; if (u.variant() != 2) null else u.version().toShort() } }
            "uuidv4" -> if (PostgresVersion.default.major < 18) null else { arity(0); BCall(Uuid, emptyList(), false, name) { _, _ -> java.util.UUID.randomUUID() } }
            "uuidv7" -> if (PostgresVersion.default.major < 18) null else { arity(0, 1); BCall(Uuid, args.map { a.coerce(it, Interval) }, false, name) { v, _ ->
                val shift = (v.getOrNull(0) as? PgInterval)?.let { (it.months * 30L + it.days) * 86_400_000L + it.micros / 1000 } ?: 0L
                val ms = System.currentTimeMillis() + shift; val r = java.security.SecureRandom()
                val hi = (ms shl 16) or (0x7000L) or (r.nextInt(1 shl 12).toLong())
                val lo = (r.nextLong() and 0x3FFFFFFFFFFFFFFFL) or Long.MIN_VALUE
                java.util.UUID(hi, lo) } }
            "gamma" -> if (PostgresVersion.default.major < 18) null else double(::gamma)
            "lgamma" -> if (PostgresVersion.default.major < 18) null else double { x -> lgamma(x) }
            "casefold" -> if (PostgresVersion.default.major < 18) null else { arity(1); BCall(Text, listOf(text(0)), true, name) { v, _ -> (v[0] as String).uppercase().lowercase() } }
            "crc32", "crc32c" -> if (PostgresVersion.default.major < 18) null else { arity(1)
                val arg = if (args[0].type === UnknownType || TypeSupport.isTextLike(args[0].type)) a.cast(args[0], Bytea) else a.coerce(args[0], Bytea)
                BCall(Int8, listOf(arg), true, name) { v, _ -> val b = v[0] as ByteArray
                    if (name == "crc32") java.util.zip.CRC32().also { it.update(b) }.value else java.util.zip.CRC32C().also { it.update(b) }.value } }
            "array_reverse" -> if (PostgresVersion.default.major < 18) null else { arity(1); val t = args[0].type as? ArrayType ?: noFn(); BCall(t, listOf(args[0]), true, name) { v, _ -> (v[0] as List<*>).reversed() } }
            "pg_get_viewdef" -> { if (args.size !in 1..2) noFn()
                val first = if (args[0].type === UnknownType) a.coerce(args[0], RegClass) else args[0]
                if (args.size == 2 && args[1].type !== Bool && args[1].type !== UnknownType && !TypeSupport.isInteger(args[1].type)) noFn()
                val pretty = args.getOrNull(1)?.let { if (TypeSupport.isInteger(it.type)) null else a.coerce(it, Bool) }
                BCall(Text, listOf(a.coerce(first, Oid)) + listOfNotNull(pretty), true, name) { v, c ->
                    val session = c.env as EngineSession
                    val view = session.db.allViews().firstOrNull { session.db.oidOf(it) == (v[0] as Long) }
                        ?: return@BCall null
                    try { ViewDeparser(session, v.getOrNull(1) == true).view(view) } catch (e: ViewDeparser.Unsupported) { throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "cannot write the definition of this view yet: ${e.what}") } } }
            "pg_collation_for" -> { arity(1)
                val b = args[0]
                if (b.type !== UnknownType && !TypeSupport.isTextLike(b.type)) throw PgException(SqlState.DATATYPE_MISMATCH, "collations are not supported by type ${TypeSupport.display(b.type)}")
                BCall(Text, listOf(b), false, name) { _, c ->
                    val name0 = b.collation ?: if (TypeSupport.unwrap(b.type) === Name) "C" else "default"
                    val user = (c.env as EngineSession).userCollation(name0)
                    val shown = if (user != null) Library.quoteIdent(user.name).let { q -> if (c.env.relationPath().contains(user.schema)) q else Library.quoteIdent(user.schema) + "." + q } else "\"$name0\""
                    if (user != null) shown else Library.quoteIdent(name0).let { if (it == name0 && name0 != "default") "\"$name0\"" else it }.let { "\"$name0\"" }
                } }
            "pg_collation_is_visible" -> { arity(1)
                BCall(Bool, listOf(a.coerce(args[0], Oid)), true, name) { v, c -> val s = c.env as EngineSession
                    val uc = s.db.allCollations().firstOrNull { s.db.oidOf(it) == (v[0] as Long) }
                    if (uc != null) uc.schema in s.relationPath() else Collations.nameOf(v[0] as Long)?.let { true } } }
            "pg_get_statisticsobjdef", "pg_get_statisticsobjdef_columns", "pg_get_statisticsobjdef_expressions" -> { arity(1)
                BCall(if (name.endsWith("expressions")) ArrayType(Text) else Text, listOf(a.coerce(args[0], Oid)), true, name) { v, c ->
                    val sess = c.env as EngineSession
                    val o = sess.db.allStatistics().firstOrNull { sess.db.oidOf(it) == (v[0] as Long) } ?: return@BCall null
                    when (name) {
                        "pg_get_statisticsobjdef" -> ExtendedStatistics.definition(sess, o)
                        "pg_get_statisticsobjdef_columns" -> ExtendedStatistics.items(o).joinToString(", ")
                        else -> if (o.exprs.isEmpty()) null else o.exprs.map { Deparse.expr(it) }
                    }
                } }
            "pg_get_functiondef", "pg_get_function_arguments", "pg_get_function_identity_arguments", "pg_get_function_result" -> { arity(1)
                val session = PlScopes.session.get()
                BCall(Text, listOf(a.coerce(args[0], Oid)), true, name) { v, c ->
                    val db = (c.env as EngineSession).db
                    val fn = db.allFunctions().firstOrNull { db.oidOf(it) == (v[0] as Long) } ?: return@BCall RegistryTypes.functionByOid(PostgresVersion.default.major, v[0] as Long)?.let { Definitions.builtin(it, name) }
                    when (name) {
                        "pg_get_functiondef" -> Definitions.functionDef(fn)
                        "pg_get_function_arguments" -> Definitions.arguments(fn)
                        "pg_get_function_identity_arguments" -> Definitions.arguments(fn, identityOnly = true)
                        else -> if (fn.procedure) null else Definitions.result(fn)
                    } } }
            "lastval" -> { arity(0); BCall(Int8, emptyList(), false, name) { _, c -> c.env.lastval() } }
            "querytree" -> { arity(1); if (args[0].type !== TsQueryType) noFn(); BCall(Text, listOf(args[0]), true, name) { v, _ -> v[0].toString() } }
            "tsquery_phrase" -> { arity(2); if (args[0].type !== TsQueryType || args[1].type !== TsQueryType) noFn(); TextSearchSql.binary(a, "<->", args[0], args[1]) }
            else -> null
        }
    }
}

/** Set-returning functions that are another one in disguise: `string_to_table(s, d)` is `unnest(string_to_array(s, d))`, `generate_subscripts(a, n)` counts from `array_lower` to `array_upper`. */
internal object SrfRewrites {
    val names = setOf("string_to_table", "generate_subscripts", "skeys", "svals", "each")
    fun rewrite(e: com.sunbeamforce.lethe.sql.Expr.Call): com.sunbeamforce.lethe.sql.Expr.Call {
        fun call(n: String, vararg args: com.sunbeamforce.lethe.sql.Expr) = com.sunbeamforce.lethe.sql.Expr.Call(com.sunbeamforce.lethe.sql.QName(null, n), args.toList())
        return when (e.name.name) {
            "each" -> if (e.args.size == 1) call("unnest", call("akeys", e.args[0]), call("avals", e.args[0])) else e
            "skeys" -> if (e.args.size == 1) call("unnest", call("akeys", e.args[0])) else e
            "svals" -> if (e.args.size == 1) call("unnest", call("avals", e.args[0])) else e
            "string_to_table" -> if (e.args.size in 2..3) call("unnest", call("string_to_array", *e.args.toTypedArray())) else e
            "generate_subscripts" -> if (e.args.size == 2) call("generate_series", call("array_lower", e.args[0], e.args[1]), call("array_upper", e.args[0], e.args[1]))
                else if (e.args.size == 3 && (e.args[2] as? com.sunbeamforce.lethe.sql.Expr.Const)?.text?.lowercase() in setOf("f", "false")) rewrite(e.copy(args = e.args.take(2)))
                else if (e.args.size == 3) call("generate_series", call("array_upper", e.args[0], e.args[1]), call("array_lower", e.args[0], e.args[1]), com.sunbeamforce.lethe.sql.Expr.Const(com.sunbeamforce.lethe.sql.Expr.Const.Kind.INTEGER, "-1"))
                else e
            else -> e
        }
    }
}
