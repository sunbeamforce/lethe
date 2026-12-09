// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.PgException
import com.sunbeamforce.lethe.engine.types.SqlState

/** One configuration parameter: the facts `pg_settings` reports about it (see `settings.tsv`). */
internal class SettingDef(val name: String, val vartype: String, val unit: String, val context: String, val min: String, val max: String, val enumvals: List<String>, val bootVal: String) {
    val key: String get() = name.lowercase()
}

/**
 * The typed table of configuration parameters. `SET`, `RESET`, `SHOW`, `current_setting`, `set_config` and `pg_settings` go through it: values are checked against the parameter's
 * type, range and allowed words (22023), parameters that cannot be changed at run time are refused (55P02), and values print in the normalised form (`1GB`, `5s`).
 */
internal object Settings {
    val all: Map<String, SettingDef> by lazy {
        val text = Settings::class.java.getResourceAsStream("/com/sunbeamforce/lethe/engine/settings.tsv")!!.bufferedReader(Charsets.UTF_8).readLines()
        val m = LinkedHashMap<String, SettingDef>()
        for (line in text.drop(1)) {
            if (line.isBlank()) continue
            val f = line.split('\t')
            fun at(i: Int) = f.getOrElse(i) { "" }
            val d = SettingDef(at(0), at(1), at(2), at(3), at(4), at(5), at(6).split('|').filter { it.isNotEmpty() }, at(7))
            m[d.key] = d
        }
        m
    }

    fun find(name: String): SettingDef? = all[name.lowercase()]

    // ---- units ---------------------------------------------------------------------------------------------------------------------

    /** How many bytes one base unit of a memory parameter is, or null when the unit is not a memory unit. */
    private fun memoryBase(unit: String): Long? = when (unit) { "B" -> 1L; "kB" -> 1024L; "8kB" -> 8192L; "MB" -> 1_048_576L; else -> null }
    /** How many microseconds one base unit of a time parameter is, or null. */
    private fun timeBase(unit: String): Long? = when (unit) { "ms" -> 1_000L; "s" -> 1_000_000L; "min" -> 60_000_000L; else -> null }

    private val memoryUnits = listOf("TB" to (1L shl 40), "GB" to (1L shl 30), "MB" to (1L shl 20), "kB" to (1L shl 10), "B" to 1L)
    private val timeUnits = listOf("d" to 86_400_000_000L, "h" to 3_600_000_000L, "min" to 60_000_000L, "s" to 1_000_000L, "ms" to 1_000L, "us" to 1L)

    private fun invalid(def: SettingDef, raw: String, hint: String? = null): Nothing =
        throw PgException(SqlState.INVALID_PARAMETER_VALUE, "invalid value for parameter \"${def.name}\": \"$raw\"").also { if (hint != null) it.hint = hint }

    // ---- reading and printing values -------------------------------------------------------------------------------------------------

    /** The value as a count of base units (an integer parameter with or without a unit suffix in the text), or null when the text is not a number of that kind. */
    private fun parseInteger(def: SettingDef, raw: String): Long? {
        val s = raw.trim()
        val m = Regex("^([+-]?\\d+(?:\\.\\d+)?)\\s*([A-Za-z]*)$").matchEntire(s) ?: return null
        val number = m.groupValues[1].toBigDecimal(); val suffix = m.groupValues[2]
        if (suffix.isEmpty()) return number.setScale(0, java.math.RoundingMode.HALF_UP).longValueExact()
        val mem = memoryBase(def.unit); val time = timeBase(def.unit)
        val factor = (when { mem != null -> memoryUnits.firstOrNull { it.first == suffix }?.second; time != null -> timeUnits.firstOrNull { it.first == suffix }?.second; else -> null }) ?: return null
        val base = (mem ?: time)!!
        return (number * factor.toBigDecimal() / base.toBigDecimal()).setScale(0, java.math.RoundingMode.HALF_UP).longValueExact()
    }

    /** A count of base units as the server prints it: the largest unit that divides it evenly (`1GB`, `5s`). */
    private fun printInteger(def: SettingDef, v: Long): String {
        if (v == 0L) return "0"
        memoryBase(def.unit)?.let { base ->
            val bytes = v * base
            for ((u, f) in memoryUnits) if (bytes % f == 0L) return "${bytes / f}$u"
        }
        timeBase(def.unit)?.let { base ->
            val micros = v * base
            for ((u, f) in timeUnits) if (micros % f == 0L && f >= base) return "${micros / f}$u"
        }
        return v.toString()
    }

    private fun printReal(d: Double): String = if (d == Math.rint(d) && Math.abs(d) < 1e15) d.toLong().toString() else d.toString().removeSuffix(".0")

    private val trueWords = listOf("true", "yes", "on", "1"); private val falseWords = listOf("false", "no", "off", "0")
    private fun parseBool(raw: String): Boolean? {
        val s = raw.trim().lowercase()
        if (s.isEmpty()) return null
        fun matches(words: List<String>, minLen: Map<String, Int>) = words.any { w -> s.length <= w.length && w.startsWith(s) && s.length >= (minLen[w] ?: 1) }
        val t = matches(trueWords, mapOf("on" to 2)); val f = matches(falseWords, mapOf("off" to 2, "on" to 2))
        return if (t && !f) true else if (f && !t) false else null
    }

    /** The value in the form the server stores and prints, after checking it. [def] is the parameter, [raw] the text written in `SET`. */
    fun normalize(def: SettingDef, raw: String, current: String? = null): String = when (def.vartype) {
        "bool" -> (parseBool(raw) ?: throw PgException(SqlState.INVALID_PARAMETER_VALUE, "parameter \"${def.name}\" requires a Boolean value")).let { if (it) "on" else "off" }
        "integer" -> {
            val v = parseInteger(def, raw) ?: invalid(def, raw)
            val lo = def.min.toLongOrNull(); val hi = def.max.toLongOrNull()
            if ((lo != null && v < lo) || (hi != null && v > hi)) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "${printWithUnit(def, v)} is outside the valid range for parameter \"${def.name}\" (${def.min} .. ${def.max})")
            printInteger(def, v)
        }
        "real" -> {
            val d = raw.trim().toDoubleOrNull() ?: invalid(def, raw)
            val lo = def.min.toDoubleOrNull(); val hi = def.max.toDoubleOrNull()
            if ((lo != null && d < lo) || (hi != null && d > hi)) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "${printReal(d)} is outside the valid range for parameter \"${def.name}\" (${def.min} .. ${def.max})")
            printReal(d)
        }
        "enum" -> {
            val s = raw.trim()
            def.enumvals.firstOrNull { it.equals(s, true) } ?: (if ("on" in def.enumvals && "off" in def.enumvals) parseBool(s)?.let { if (it) "on" else "off" } else null)
                ?: invalid(def, raw, "Available values: ${def.enumvals.joinToString(", ")}.")
        }
        else -> checkString(def, raw, current)
    }

    private fun printWithUnit(def: SettingDef, v: Long): String = if (def.unit.isEmpty()) v.toString() else "$v ${def.unit}"

    /** `DateStyle` is an output style and a field order; a value that names only one keeps the other from [current] (`ISO, MDY` by default). */
    private fun dateStyle(def: SettingDef, raw: String, current: String?): String {
        val parts = (current ?: "ISO, MDY").split(',').map { it.trim() }
        var style = parts.getOrElse(0) { "ISO" }; var order = parts.getOrElse(1) { "MDY" }
        for (w in raw.split(',', ' ').map { it.trim() }.filter { it.isNotEmpty() }) when (w.lowercase()) {
            "iso" -> style = "ISO"; "sql" -> style = "SQL"; "postgres" -> style = "Postgres"; "german" -> { style = "German"; order = "DMY" }
            "mdy", "us", "noneuropean" -> order = "MDY"; "dmy", "european", "euro" -> order = "DMY"; "ymd" -> order = "YMD"
            else -> invalid(def, raw)
        }
        return "$style, $order"
    }

    private fun checkString(def: SettingDef, raw: String, current: String? = null): String {
        if (def.key == "datestyle") return dateStyle(def, raw, current)
        when (def.key) {
            "default_tablespace", "temp_tablespaces" -> if (raw.isNotEmpty() && raw != "pg_default") invalid(def, raw)
            "default_table_access_method" -> if (raw != "heap") invalid(def, raw)
        }
        return raw
    }

    /** The default value in printed form. */
    fun bootValue(def: SettingDef): String = when (def.vartype) {
        "integer" -> def.bootVal.toLongOrNull()?.let { printInteger(def, it) } ?: def.bootVal
        else -> def.bootVal
    }

    /** `pg_settings.setting`: the value in the parameter's base unit (an integer for memory and time parameters). */
    fun baseValue(def: SettingDef, printed: String): String =
        if (def.vartype == "integer" && def.unit.isNotEmpty()) parseInteger(def, printed)?.toString() ?: printed else printed

    /** Why `SET` may not change this parameter, or null when it may: the context decides (PostgreSQL's 55P02 messages). */
    fun refusal(def: SettingDef): String? = when (def.context) {
        "internal" -> "parameter \"${def.name}\" cannot be changed"
        "postmaster" -> "parameter \"${def.name}\" cannot be changed without restarting the server"
        "sighup" -> "parameter \"${def.name}\" cannot be changed now"
        "backend", "superuser-backend" -> "parameter \"${def.name}\" cannot be set after connection start"
        else -> null
    }
}
