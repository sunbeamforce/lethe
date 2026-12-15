// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.registry

/** One catalog relation's built-in rows, as the generated `*Data` objects declare them (plan M10 W4, ADR 0027). */
internal interface RegistryRelation {
    val name: String
    /** Every column any major has, in the order of the first major that has it. */
    val columns: List<String>
    /** For each column, its type as `format_type` writes it on the server (`oid`, `"char"[]`, `oidvector`, ...). */
    val columnTypes: List<String>
    /** For each column, the majors (comma separated) that have it. */
    val columnMajors: List<String>
    /** The rows as text: one line per row, the majors that have it first, then the fields, separated by a broken bar; text fields escape backslash, tab, newline and return; `\N` is NULL. */
    val chunks: List<String>
}

/** The rows of a relation as PostgreSQL [major] has them. */
internal class RegistryRows(val columns: List<String>, val types: List<String>, val rows: List<Array<String?>>) {
    private val index = columns.withIndex().associate { it.value to it.index }
    fun column(name: String): Int = index[name] ?: throw IllegalArgumentException("no column $name")
}

/** Reads the generated declarations. Parsed on first use of a relation and kept: the data is immutable and shared by every database in the JVM. */
internal object Registry {
    private const val SEP = '¦'
    private val cache = java.util.concurrent.ConcurrentHashMap<Pair<String, Int>, RegistryRows>()

    private val all: Map<String, RegistryRelation> by lazy {
        listOf<RegistryRelation>(PgProcData, PgOperatorData, PgCastData, PgAggregateData, PgLanguageData, PgAmData, PgOpclassData, PgOpfamilyData, PgAmopData, PgAmprocData, PgCollationData,
            PgTsConfigData, PgTsConfigMapData, PgTsDictData, PgTsParserData, PgTsTemplateData, PgConversionData, PgTypeData, PgDescriptionData, PgClassData, PgAttributeData, PgIndexData, PgDatabaseData, PgRewriteData, PgConstraintData, PgExtensionData, PgDependData, PgEventTriggerData, PgForeignDataWrapperData, PgForeignServerData, PgForeignTableData, PgPublicationData, PgPublicationNamespaceData, PgPublicationRelData, PgRangeData, PgShdescriptionData, PgSubscriptionData, PgSubscriptionRelData, PgTablespaceData, PgUserMappingData, PgInitPrivsData, PgSeclabelData, PgShseclabelData, PgTransformData).associateBy { it.name }
    }

    fun relations(): Set<String> = all.keys

    fun rows(relation: String, major: Int): RegistryRows = cache.getOrPut(relation to major) {
        parse(all[relation] ?: throw IllegalArgumentException("no registry relation $relation"), major)
    }

    /** The rows of one declaration as [major] has them (not cached: the caller keeps what it needs). */
    fun parse(r: RegistryRelation, major: Int): RegistryRows {
        val keepColumns = r.columns.indices.filter { major.toString() in r.columnMajors[it].split(',') }
        val out = ArrayList<Array<String?>>()
        for (chunk in r.chunks) for (line in chunk.split('\n')) {
            if (line.isEmpty()) continue
            val at = line.indexOf(SEP)
            if (major.toString() !in line.substring(0, at).split(',')) continue
            val fields = split(line.substring(at + 1))
            out += Array(keepColumns.size) { fields[keepColumns[it]] }
        }
        return RegistryRows(keepColumns.map { r.columns[it] }, keepColumns.map { r.columnTypes[it] }, out)
    }

    private fun split(s: String): List<String?> {
        val out = ArrayList<String?>(); var start = 0
        while (true) {
            val i = s.indexOf(SEP, start)
            val field = if (i < 0) s.substring(start) else s.substring(start, i)
            out += unescape(field)
            if (i < 0) break
            start = i + 1
        }
        return out
    }

    private fun unescape(f: String): String? {
        if (f == "\\N") return null
        if (f.indexOf('\\') < 0) return f
        val sb = StringBuilder(f.length); var i = 0
        while (i < f.length) {
            val c = f[i]
            if (c == '\\' && i + 1 < f.length) { when (f[i + 1]) { 't' -> sb.append('\t'); 'n' -> sb.append('\n'); 'r' -> sb.append('\r'); '\\' -> sb.append('\\'); else -> sb.append(c).append(f[i + 1]) }; i += 2 }
            else { sb.append(c); i++ }
        }
        return sb.toString()
    }
}
