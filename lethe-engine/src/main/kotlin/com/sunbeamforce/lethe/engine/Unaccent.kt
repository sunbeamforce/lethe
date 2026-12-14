// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import java.text.Normalizer

/** The `unaccent` extension: letters lose their accents (`unaccent.rules` of PostgreSQL: decomposition, plus a table for letters that do not decompose). */
internal object Unaccent {
    private fun installed() = PlScopes.session.get()?.db?.extensions?.containsKey("unaccent") == true

    /** Letters the rules file maps that Unicode does not decompose into a base letter and a mark. */
    private val special: Map<Int, String> = buildMap {
        fun m(from: String, to: String) { from.split(' ').zip(to.split(' ')).forEach { (f, t) -> put(f.codePointAt(0), t) } }
        m("Æ æ Œ œ ß Ø ø Đ đ Ð ð Ł ł Þ þ Ħ ħ Ŋ ŋ ı Ŧ ŧ Ƒ ƒ ĸ ŉ Ĳ ĳ ſ Ŀ ŀ × ÷ © ® ¼ ½ ¾", "AE ae OE oe ss O o D d D d L l TH th H h N n i T t F f q 'n IJ ij s L l * / (C) (R) 1/4 1/2 3/4")
        m("ƀ Ɓ Ƃ ƃ Ƈ ƈ Ɖ Ɗ Ƌ ƌ Ɛ Ɠ ƕ Ɩ Ɨ Ƙ ƙ ƚ Ɲ ƞ Ƣ ƣ Ƥ ƥ ƫ Ƭ ƭ Ʈ Ʋ Ƴ ƴ Ƶ ƶ", "b B B b C c D D D d E G hv I I K k l N n OI oi P p t T t T V Y y Z z")
        m("Ǆ ǅ ǆ Ǉ ǈ ǉ Ǌ ǋ ǌ Ǳ ǲ ǳ ﬀ ﬁ ﬂ ﬃ ﬄ ﬅ ﬆ", "DZ Dz dz LJ Lj lj NJ Nj nj DZ Dz dz ff fi fl ffi ffl st st")
        m("ȡ Ȥ ȥ ȴ ȵ ȶ ȷ ȸ ȹ Ⱥ Ȼ ȼ Ƚ Ⱦ ȿ ɀ Ƀ Ʉ Ɇ ɇ Ɉ ɉ Ɍ ɍ Ɏ ɏ", "d Z z l n t j db qp A C c L T s z B U E e J j R r Y y")
        m("ё Ё", "е Е")
        m("ẚ ẜ ẝ ẞ Ỻ ỻ Ỽ ỽ Ỿ ỿ Ǥ ǥ", "a s s SS LL ll V v Y y G g")
    }

    fun unaccent(s: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i); i += Character.charCount(cp)
            if (cp == 0xBC || cp == 0xBD || cp == 0xBE) { sb.append(if (PostgresVersion.default.major >= 17) " " else "").append(when (cp) { 0xBC -> "1/4"; 0xBD -> "1/2"; else -> "3/4" }); continue }          // 17 and later write the fractions with a space in front
            special[cp]?.let { sb.append(it); continue }
            if (cp < 0xC0) { sb.appendCodePoint(cp); continue }
            val d = Normalizer.normalize(String(Character.toChars(cp)), Normalizer.Form.NFD)
            if (d.length == String(Character.toChars(cp)).length && d[0].code == cp) sb.appendCodePoint(cp)
            else {
                val stripped = d.filter { Character.getType(it) != Character.NON_SPACING_MARK.toInt() }
                // a letter that decomposes into another non-ASCII letter (Ǣ is Æ with a macron) is not in the rules and stays as it is
                // (Greek letters do lose their accents: ά is α)
                val greek = stripped.isNotEmpty() && stripped.all { it.code in 0x370..0x3FF }
                if (stripped.isEmpty() || (!greek && stripped.any { it.code >= 0x80 })) sb.appendCodePoint(cp) else sb.append(stripped)
            }
        }
        return sb.toString()
    }

    fun call(a: Analyzer, name: String, args: List<Bound>): Bound? {
        if (name != "unaccent" || !installed()) return null
        fun noFn(): Nothing = throw PgException(SqlState.UNDEFINED_FUNCTION, "function unaccent(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")
        fun textual(b: Bound) = b.type === UnknownType || TypeSupport.isTextLike(b.type)
        return when (args.size) {
            1 -> { if (!textual(args[0])) noFn(); BCall(Text, listOf(a.coerce(args[0], Text)), true, name) { v, _ -> unaccent(v[0] as String) } }
            2 -> { if (!textual(args[1])) noFn(); BCall(Text, listOf(a.coerce(args[0], Text), a.coerce(args[1], Text)), true, name) { v, _ ->
                if ((v[0] as String).substringAfterLast('.') != "unaccent") throw PgException("42704", "text search dictionary \"${v[0]}\" does not exist")
                unaccent(v[1] as String) } }
            else -> noFn()
        }
    }
}
