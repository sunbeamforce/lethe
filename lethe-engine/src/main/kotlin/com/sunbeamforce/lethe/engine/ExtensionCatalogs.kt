// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.registry.Registry
import com.sunbeamforce.lethe.engine.registry.RegistryRows
import com.sunbeamforce.lethe.engine.registry.ext.ExtensionIndex
import com.sunbeamforce.lethe.engine.types.*
import java.util.concurrent.ConcurrentHashMap

/**
 * The catalog rows `CREATE EXTENSION` adds (plan M10 W4d, ADR 0027): the generated declarations hold them as `~N` (N after the extension's own oid), and a database that
 * installs the extension reserves a block of oids and reads them at those places. The types Lethe implements itself keep the identifiers their Kotlin objects have.
 */
internal object ExtensionRows {
    private val engineTypes: Map<String, Long> = mapOf("citext" to Citext.oid, "_citext" to Citext.ARRAY_OID, "hstore" to Hstore.oid, "_hstore" to Hstore.ARRAY_OID, "ltree" to LtreeType.oid, "_ltree" to LtreeType.ARRAY_OID,
        "lquery" to LqueryType.oid, "_lquery" to LqueryType.ARRAY_OID, "ltxtquery" to LtxtqueryType.oid, "_ltxtquery" to LtxtqueryType.ARRAY_OID).mapValues { it.value.toLong() }
    private val OFFSET = Regex("~(\\d+)")
    private val raw = ConcurrentHashMap<Triple<String, String, Int>, java.util.Optional<RegistryRows>>()
    private val spans = ConcurrentHashMap<String, Int>()

    /** The version `CREATE EXTENSION` installs on PostgreSQL [major], as its `pg_extension` row says. */
    fun version(ext: String, major: Int): String? = parsed(ext, "pg_extension", major)?.let { r -> r.rows.firstOrNull()?.get(r.column("extversion")) }

    fun known(ext: String) = ExtensionIndex.all.containsKey(ext)

    private fun parsed(ext: String, relation: String, major: Int): RegistryRows? = raw.getOrPut(Triple(ext, relation, major)) {
        java.util.Optional.ofNullable(ExtensionIndex.all[ext]?.relations?.get(relation)?.let { Registry.parse(it, major) })
    }.orElse(null)

    /** How many oids the extension's objects take: one more than the largest offset in any of its rows. */
    fun span(ext: String): Int = spans.getOrPut(ext) {
        var max = 0
        for (rel in ExtensionIndex.all[ext]?.relations?.values.orEmpty()) for (chunk in rel.chunks) for (m in OFFSET.findAll(chunk)) max = maxOf(max, m.groupValues[1].toInt())
        max + 1
    }

    /** Offset to the oid of the type Lethe implements, for the types of this extension. */
    private fun overrides(ext: String, major: Int): Map<Int, Long> {
        val t = parsed(ext, "pg_type", major) ?: return emptyMap()
        val o = t.column("oid"); val n = t.column("typname")
        return t.rows.mapNotNull { r -> engineTypes[r[n]]?.let { oid -> OFFSET.matchEntire(r[o]!!)?.groupValues?.get(1)?.toInt()?.let { it to oid } } }.toMap()
    }

    private fun functionNames(ext: String, major: Int): Map<Int, String> {
        val t = parsed(ext, "pg_proc", major) ?: return emptyMap()
        val o = t.column("oid"); val n = t.column("proname")
        return t.rows.mapNotNull { r -> OFFSET.matchEntire(r[o]!!)?.groupValues?.get(1)?.toInt()?.let { it to r[n]!! } }.toMap()
    }

    /** The rows of [relation] this extension added, as maps by column name, with the identifiers placed at [base]. */
    fun rows(ext: String, relation: String, major: Int, base: Long): List<Map<String, Any?>> {
        val r = parsed(ext, relation, major) ?: return emptyList()
        val ov = overrides(ext, major); val names = functionNames(ext, major)
        fun place(v: String) = OFFSET.replace(v) { m -> (ov[m.groupValues[1].toInt()] ?: (base + m.groupValues[1].toLong())).toString() }
        val types = r.types.map { RegistryTypes.typeOf(it) }
        val session = Session.DEFAULT
        return r.rows.map { rawRow ->
            val out = HashMap<String, Any?>()
            for (i in rawRow.indices) {
                val v = rawRow[i]?.let { place(it) }
                out[r.columns[i]] = if (v == null) null else if (types[i] === RegObjType.RegProc) {
                    val oid = v.toLong(); PgReg(oid, if (oid == 0L) "-" else if (oid < 16384) RegistryTypes.functionName(major, oid) ?: v else names[(oid - base).toInt()] ?: v)
                } else types[i].parse(v, session)
            }
            out
        }
    }
}
