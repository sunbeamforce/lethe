// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import java.math.BigDecimal
import java.math.RoundingMode

/** `to_char(number, pattern)`: the digit, sign, scientific, ordinal and Roman-numeral templates. */
internal object NumberFormat {
    private sealed interface El {
        data class Digit(val zero: Boolean) : El
        data object Comma : El
        data object Point : El
        data class Lit(val text: String) : El
    }

    private class Pattern(val elements: List<El>, val fm: Boolean, val sign: String?, val signLeading: Boolean, val eeee: Boolean, val th: String?, val roman: String?)

    private fun parse(fmt: String): Pattern {
        val els = ArrayList<El>(); var fm = false; var sign: String? = null; var leading = true; var eeee = false; var th: String? = null; var roman: String? = null
        var i = 0
        fun digitsSoFar() = els.any { it is El.Digit }
        while (i < fmt.length) {
            val rest = fmt.substring(i)
            when {
                rest.startsWith("\"") -> { val sb = StringBuilder(); i++; while (i < fmt.length && fmt[i] != '"') { if (fmt[i] == '\\' && i + 1 < fmt.length) i++; sb.append(fmt[i]); i++ }; i++; els += El.Lit(sb.toString()) }
                rest.startsWith("FM", true) -> { fm = true; i += 2 }
                rest.startsWith("EEEE") -> { eeee = true; i += 4 }
                rest.startsWith("PR", true) -> { sign = "PR"; leading = false; i += 2 }
                rest.startsWith("PL", true) -> { sign = "PL"; leading = !digitsSoFar(); i += 2 }
                rest.startsWith("SG", true) -> { sign = "SG"; leading = !digitsSoFar(); i += 2 }
                rest.startsWith("MI", true) -> { sign = "MI"; leading = false; i += 2 }
                rest.startsWith("TH", true) -> { th = rest.substring(0, 2); i += 2 }
                rest.startsWith("RN", true) -> { roman = rest.substring(0, 2); i += 2 }
                rest[0] == 'S' || rest[0] == 's' -> { sign = "S"; leading = !digitsSoFar(); i++ }
                rest[0] == '9' -> { els += El.Digit(false); i++ }
                rest[0] == '0' -> { els += El.Digit(true); i++ }
                rest[0] == ',' || rest[0] == 'G' || rest[0] == 'g' -> { els += El.Comma; i++ }
                rest[0] == '.' || rest[0] == 'D' || rest[0] == 'd' -> { els += El.Point; i++ }
                rest[0] == 'L' || rest[0] == 'l' || rest[0] == 'V' || rest[0] == 'v' || rest[0] == 'B' || rest[0] == 'b' -> throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "to_char pattern \"${rest[0]}\" is not supported yet")
                else -> { els += El.Lit(rest[0].toString()); i++ }
            }
        }
        return Pattern(els, fm, sign, leading, eeee, th, roman)
    }

    private val ROMAN = listOf(1000 to "M", 900 to "CM", 500 to "D", 400 to "CD", 100 to "C", 90 to "XC", 50 to "L", 40 to "XL", 10 to "X", 9 to "IX", 5 to "V", 4 to "IV", 1 to "I")
    private fun roman(n: Int): String { var r = n; val sb = StringBuilder(); for ((v, s) in ROMAN) while (r >= v) { sb.append(s); r -= v }; return sb.toString() }
    private fun ordinal(n: Long): String { val m100 = n % 100; return if (m100 in 11..13) "th" else when ((n % 10).toInt()) { 1 -> "st"; 2 -> "nd"; 3 -> "rd"; else -> "th" } }

    fun format(value: BigDecimal, nan: Boolean, fmt: String): String {
        val p = parse(fmt)
        if (p.roman != null) {
            val n = value.setScale(0, RoundingMode.HALF_UP).toInt()
            if (n !in 1..3999) return "###############"
            val r = roman(n).let { if (p.roman == "rn") it.lowercase() else it }
            return if (p.fm) r else r.padStart(15)
        }
        val neg = value.signum() < 0
        val point = p.elements.indexOfFirst { it is El.Point }
        val intEls = if (point < 0) p.elements else p.elements.subList(0, point)
        val fracEls = if (point < 0) emptyList() else p.elements.subList(point + 1, p.elements.size)
        val intPositions = intEls.count { it is El.Digit }
        val fracPositions = fracEls.count { it is El.Digit }
        val sb = StringBuilder()
        if (p.eeee) {
            val abs = value.abs()
            val exp = if (abs.signum() == 0) 0 else abs.precision() - abs.scale() - 1
            val mant = if (abs.signum() == 0) BigDecimal.ZERO else abs.movePointLeft(exp).setScale(fracPositions, RoundingMode.HALF_UP)
            val body = mant.toPlainString() + "e" + (if (exp < 0) "-" else "+") + Math.abs(exp).toString().padStart(2, '0')
            return (if (neg) "-" else " ") + body
        }
        val rounded = value.abs().setScale(fracPositions, RoundingMode.HALF_UP)
        val plain = rounded.toPlainString()
        val intDigits = plain.substringBefore('.').let { if (it == "0" && intPositions > 0 && !intEls.any { e -> e is El.Digit && e.zero } && false) "" else it }
        val fracDigits = if (plain.contains('.')) plain.substringAfter('.') else ""
        val intText = if (intDigits == "0" && fracPositions > 0 && intEls.none { it is El.Digit && it.zero }) "" else intDigits          // a zero before the point shows for a 0 position, or when no fraction follows
        var overflow = intText.length > intPositions
        var pos = 0; var started = false
        val pad = intPositions - intText.length
        for (e in intEls) when (e) {
            is El.Digit -> { val idx = pos - pad; pos++
                if (overflow) sb.append('#') else if (idx >= 0) { sb.append(intText[idx]); started = true } else if (e.zero) { sb.append('0'); started = true } else sb.append(' ') }
            El.Comma -> sb.append(if (overflow) '#' else if (started) ',' else ' ')
            is El.Lit -> sb.append(e.text)
            El.Point -> {}
        }
        // an integer part of 0 with only 9 positions leaves the point at the front; Postgres then shows the 0 when the value is below 1 and the pattern has a digit before the point
        if (intText.isEmpty() && !overflow && intPositions > 0 && sb.isNotBlank().not() && fracPositions > 0 && false) sb.setLength(0)
        var fracOut = ""
        if (point >= 0) {
            val f = StringBuilder(); var di = 0
            for (e in fracEls) when (e) { is El.Digit -> { f.append(if (overflow) '#' else fracDigits.getOrElse(di) { '0' }); di++ }; is El.Lit -> f.append(e.text); else -> f.append(if (e === El.Comma) "," else "") }
            fracOut = f.toString()
            if (p.fm && !overflow) {
                // fill mode drops trailing zeros of 9 positions, then the point if nothing follows it
                var cut = fracOut.length
                var k = fracEls.size - 1
                while (k >= 0 && cut > 0) { val e = fracEls[k]; if (e is El.Digit && !e.zero && fracOut[cut - 1] == '0') { cut--; k-- } else break }
                fracOut = fracOut.substring(0, cut)
            }
        }
        // the sign slot and any sign go in front of the first digit position, after literal text that precedes it
        val firstDigit = intEls.indexOfFirst { it is El.Digit }.let { if (it < 0) intEls.size else it }
        val prefixLen = intEls.subList(0, firstDigit).sumOf { (it as? El.Lit)?.text?.length ?: 0 }
        var out = sb.toString() + (if (point >= 0) "." + fracOut else "")
        val signChar = if (neg && rounded.signum() != 0 || neg && value.signum() < 0) "-" else "+"
        val s = p.sign
        out = when {
            s == null -> { val pre = out.substring(0, prefixLen); val body = " " + out.substring(prefixLen); val first = body.indexOfFirst { it != ' ' }.let { if (it < 0) body.length else it }
                pre + if (neg) body.substring(0, maxOf(first - 1, 0)) + "-" + body.substring(first) else body }
            s == "PR" -> if (neg) { val first = out.indexOfFirst { it != ' ' }; out.substring(0, maxOf(first, 0)) + "<" + out.substring(first) + ">" } else " $out "
            s == "MI" -> out + (if (neg) "-" else " ")
            s == "PL" -> if (p.signLeading) (if (neg) "-" else "+") + " " + out else out + (if (neg) "-" else "+")
            s == "SG" -> (if (neg) "-" else "+") + out
            else -> if (p.signLeading) { val body = " $out"; val first = body.indexOfFirst { it != ' ' }.let { if (it < 0) body.length else it }; body.substring(0, maxOf(first - 1, 0)) + signChar + body.substring(first) } else out + signChar
        }
        if (p.th != null && !overflow) { val n = intText.toLongOrNull() ?: 0; val suffix = ordinal(n).let { if (p.th == "TH") it.uppercase() else it }; out += suffix }
        if (p.fm) out = out.trimStart(' ').let { if (s == "MI" || s == "PR") it.trimEnd(' ') else it }
        return out
    }

    /** `to_number(text, pattern)`: reads the digits, the point, the sign and currency text the pattern allows. */
    fun parseNumber(input: String, fmt: String): BigDecimal {
        val upper = fmt.uppercase()
        val point = Regex("[.D]").find(upper)?.value
        val currency = "L" in upper.replace("PL", "")
        var s = input.trim()
        var neg = false
        if (s.startsWith("<") && s.endsWith(">")) { neg = true; s = s.substring(1, s.length - 1).trim() }
        if (s.startsWith("-")) { neg = true; s = s.substring(1).trim() } else if (s.startsWith("+")) s = s.substring(1).trim()
        if (s.endsWith("-")) { neg = true; s = s.substring(0, s.length - 1).trim() } else if (s.endsWith("+")) s = s.substring(0, s.length - 1).trim()
        if (currency) s = s.removePrefix("$").trim()
        val digits = StringBuilder(); var seenPoint = false
        for (ch in s) when {
            ch.isDigit() -> digits.append(ch)
            (ch == '.' || ch == 'D') && point != null && !seenPoint -> { digits.append('.'); seenPoint = true }
            ch == ',' || ch == 'G' || ch == ' ' -> {}
            else -> break
        }
        val text = digits.toString()
        if (text.isEmpty() || text == ".") throw PgException(SqlState.INVALID_TEXT_REPRESENTATION, "invalid input syntax for type numeric: \" \"")
        val v = BigDecimal(text)
        return if (neg) v.negate() else v
    }
}
