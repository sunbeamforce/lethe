// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode

/** Session and catalog helpers: transaction ids, size functions (estimates), privilege checks (everything is allowed), input validation, comments. */
internal object SystemFunctions {
    private val started = System.currentTimeMillis()

    private fun noFn(name: String, args: List<Bound>): Nothing =
        throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")

    private fun half(x: BigInteger): BigInteger = (x + BigInteger.valueOf(if (x.signum() < 0) -1 else 1)).divide(BigInteger.TWO)

    /** `pg_size_pretty`: bytes below 10 kB, then the largest unit that keeps the number under 10240 (a bit is kept for rounding, as the server does). */
    fun pretty(size: BigInteger): String {
        val limit = BigInteger.valueOf(10 * 1024L); val limit2 = limit.shiftLeft(1) - BigInteger.ONE
        if (size.abs() < limit) return "$size bytes"
        var s = size.shiftRight(9)
        if (s.abs() < limit2) return "${half(s)} kB"
        for (unit in listOf("MB", "GB", "TB")) { s = s.shiftRight(10); if (s.abs() < limit2) return "${half(s)} $unit" }
        s = s.shiftRight(10)
        return "${half(s)} PB"
    }

    private fun sizeBytes(text: String): Long {
        val m = Regex("""^\s*([+-]?(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?)\s*([A-Za-z]*)\s*$""").matchEntire(text) ?: throw PgException("22023", "invalid size: \"$text\"")
        val mult = when (m.groupValues[2].lowercase()) {
            "", "b", "bytes" -> 1L; "kb" -> 1L shl 10; "mb" -> 1L shl 20; "gb" -> 1L shl 30; "tb" -> 1L shl 40; "pb" -> 1L shl 50
            else -> throw PgException("22023", "invalid size: \"$text\"").withDetail("Invalid size unit: \"${m.groupValues[2]}\".").also { it.hint = "Valid units are \"bytes\", \"B\", \"kB\", \"MB\", \"GB\", \"TB\", and \"PB\"." }
        }
        return (try { BigDecimal(m.groupValues[1]) } catch (e: NumberFormatException) { throw PgException("22003", "value overflows numeric format") }).multiply(BigDecimal(mult)).setScale(0, RoundingMode.HALF_UP).let { if (it.abs() > BigDecimal(Long.MAX_VALUE)) throw PgException("22003", "bigint out of range") else it.toLong() }
    }

    private fun valueWidth(v: Any?, t: PgType): Int = when {
        v == null -> 0
        t === Bool -> 1; t === Int2 -> 2; t === Int4 -> 4; t === Int8 -> 8; t === Float4 -> 4; t === Float8 -> 8
        t === Date -> 4; t === Time -> 8; t === Timestamp || t === Timestamptz -> 8; t === Interval -> 16; t === Uuid -> 16; t === Oid || t === RegClass -> 4
        v is String -> v.toByteArray(Charsets.UTF_8).size + 4
        v is ByteArray -> v.size + 4
        else -> t.format(v).length + 4
    }

    /** An estimate of the heap size of a table: its rows at 24 bytes of header plus their values, packed into 8 kB pages. */
    private fun heapBytes(t: Table, c: EvalContext): Long {
        if (t.data.sizer != null) return t.data.layout.pageCount.toLong() * 8192          // the layout model (ADR 0016)
        val snap = c.env.querySnapshot()
        var bytes = 0L; var rows = 0L
        for (v in t.data.scan()) if (v.visibleTo(snap)) { rows++; bytes += 24 + v.values.indices.sumOf { valueWidth(v.values[it], t.columns[it].type) } }
        if (rows == 0L) return 0
        val pages = (bytes + 8167) / 8168
        return pages * 8192
    }

    private fun indexBytes(t: Table, c: EvalContext): Long {
        val planner = Planner(c.env as EngineSession)
        return t.indexNames().sumOf { planner.indexPages(t, it).toLong() * 8192 }
    }

    /** The files a table has beside its main one: a toast index when a column can be stored out of line, the free-space map, and the visibility map. */
    private fun forkBytes(t: Table): Long {
        var b = 0L
        if (t.columns.any { it.type.typlen < 0 }) b += 8192
        if (t.data.layout.fsmFork) b += 3 * 8192
        if (t.data.layout.vmFork) b += 8192
        return b
    }

    private fun tableByOid(c: EvalContext, oid: Long): Table? { val s = c.env as EngineSession; return s.db.allTables().firstOrNull { s.db.oidOf(it).toLong() == oid } }

    fun call(a: Analyzer, name: String, args: List<Bound>): Bound? {
        fun arity(vararg n: Int) { if (args.size !in n) noFn(name, args) }
        fun text(i: Int) = a.coerce(args[i], Text)
        return when (name) {
            "txid_current", "pg_current_xact_id", "txid_current_if_assigned", "pg_current_xact_id_if_assigned" -> { arity(0); BCall(Int8, emptyList(), false, name) { _, c -> (c.env as EngineSession).topXid } }
            "txid_status", "pg_xact_status" -> { arity(1); BCall(Text, listOf(a.coerce(args[0], Int8)), true, name) { v, c ->
                val s = c.env as EngineSession; if ((v[0] as Long) == s.topXid) "in progress" else "committed" } }
            "pg_reload_conf" -> { arity(0); BCall(Bool, emptyList(), false, name) { _, c -> (c.env as EngineSession).reloadConf() } }
            "pg_size_pretty" -> { arity(1)
                val t = args[0].type
                when {
                    t === Int8 -> BCall(Text, listOf(args[0]), true, name) { v, _ -> pretty(BigInteger.valueOf(v[0] as Long)) }
                    t is NumericType -> BCall(Text, listOf(args[0]), true, name) { v, _ -> (v[0] as? PgNumeric.Finite)?.let { pretty(it.value.setScale(0, RoundingMode.HALF_UP).toBigInteger()) } }
                    t === UnknownType || TypeSupport.isInteger(t) -> throw PgException("42725", "function pg_size_pretty(${TypeSupport.display(t)}) is not unique").also { it.hint = "Could not choose a best candidate function. You might need to add explicit type casts." }
                    else -> noFn(name, args)
                } }
            "pg_size_bytes" -> { arity(1); BCall(Int8, listOf(text(0)), true, name) { v, _ -> sizeBytes(v[0] as String) } }
            "pg_relation_is_publishable" -> {
                arity(1)
                BCall(Bool, listOf(a.coerce(args[0], RegClass)), true, name) { v, c ->
                    val table = v[0]?.let { tableByOid(c, it as Long) }
                    table?.let { (c.env as EngineSession).publications.publishable(it) } ?: false
                }
            }
            "pg_relation_size", "pg_table_size", "pg_total_relation_size", "pg_indexes_size" -> { arity(1, 2)
                BCall(Int8, listOf(a.coerce(args[0], RegClass)) + (if (args.size == 2) listOf(text(1)) else emptyList()), true, name) { v, c ->
                    val t = tableByOid(c, v[0] as Long)
                    if (t == null) {
                        // an index: its own pages
                        val ix = Catalogs.indexByOid(c.env as EngineSession, v[0] as Long) ?: return@BCall 0L
                        return@BCall if (name == "pg_indexes_size") 0L else Planner(c.env as EngineSession).indexPages(ix.first, ix.second).toLong() * 8192
                    }
                    if (t.partitionKey != null || t.foreignServer != null) return@BCall 0L          // a partitioned table has no storage of its own
                    when (name) { "pg_relation_size" -> heapBytes(t, c); "pg_table_size" -> heapBytes(t, c) + forkBytes(t); "pg_indexes_size" -> indexBytes(t, c); else -> heapBytes(t, c) + forkBytes(t) + indexBytes(t, c) }
                } }
            "pg_database_size" -> { arity(1); BCall(Int8, listOf(args[0]), true, name) { _, c -> val s = c.env as EngineSession; 7_700_000L + s.db.allTables().sumOf { heapBytes(it, c) + indexBytes(it, c) } } }
            "pg_column_size" -> { arity(1); val x = a.defaultType(args[0]); BCall(Int4, listOf(x), true, name) { v, _ -> valueWidth(v[0], x.type).let { w -> if (x.type === Text || x.type is LimitedText || v[0] is ByteArray || x.type is NumericType) w else w } } }
            "inet_server_addr", "inet_client_addr" -> { arity(0); BCall(Inet, emptyList(), false, name) { _, _ -> PgInet(byteArrayOf(127, 0, 0, 1), 32) } }
            "inet_server_port", "inet_client_port" -> { arity(0); BCall(Int4, emptyList(), false, name) { _, _ -> if (name == "inet_server_port") 5432 else null } }
            "pg_has_role" -> { if (args.size !in 2..3) noFn(name, args); BCall(Bool, args.map { if (it.type === UnknownType) a.coerce(it, Text) else it }, false, name) { v, c -> (c.env as EngineSession).grants.hasRole(v.toList()) } }
            "num_nulls", "num_nonnulls" -> { if (args.isEmpty()) noFn(name, args); BCall(Int4, args.map { a.defaultType(it) }, false, name) { v, _ -> v.count { (it == null) == (name == "num_nulls") } } }
            "pg_postmaster_start_time", "pg_conf_load_time" -> { arity(0); BCall(Timestamptz, emptyList(), false, name) { _, _ -> PgTimestamp(started * 1000 - Temporal.EPOCH_DAYS * Temporal.USECS_PER_DAY) } }
            "pg_is_other_temp_schema" -> { arity(1); BCall(Bool, listOf(a.coerce(args[0], Oid)), true, name) { v, c -> c.env.isOtherTempSchemaOid(v[0] as Long) } }
            "pg_is_in_recovery" -> { arity(0); BCall(Bool, emptyList(), false, name) { _, _ -> false } }
            "pg_my_temp_schema" -> { arity(0); BCall(Oid, emptyList(), false, name) { _, c -> c.env.tempSchemaOid() } }
            "pg_trigger_depth" -> { arity(0); BCall(Int4, emptyList(), false, name) { _, _ -> 0 } }
            "pg_notification_queue_usage" -> { arity(0); BCall(Float8, emptyList(), false, name) { _, _ -> 0.0 } }
            "pg_client_encoding" -> { arity(0); BCall(Text, emptyList(), false, name) { _, _ -> "UTF8" } }
            "pg_char_to_encoding" -> { arity(1); BCall(Int4, listOf(text(0)), true, name) { v, _ -> when ((v[0] as String).uppercase().replace("-", "")) { "UTF8" -> 6; "SQLASCII" -> 0; "LATIN1" -> 8; else -> -1 } } }
            "pg_sleep_for" -> { arity(1); BCall(Void, listOf(a.coerce(args[0], Interval)), true, name) { v, c -> val iv = v[0] as PgInterval; c.env.sleep((iv.micros / 1_000_000.0).coerceAtLeast(0.0)); Unit } }
            "pg_sleep_until" -> { arity(1); BCall(Void, listOf(a.coerce(args[0], Timestamptz)), true, name) { v, c -> c.env.sleep(((v[0] as PgTimestamp).micros - c.env.clockTime().micros) / 1_000_000.0).also { }; Unit } }
            "pg_input_is_valid" -> { arity(2)
                BCall(Bool, listOf(text(0), text(1)), true, name) { v, c ->
                    val type = (c.env as EngineSession).resolveTypeName(v[1] as String) ?: throw PgException(SqlState.UNDEFINED_OBJECT, "type \"${v[1]}\" does not exist")
                    try { type.parse(v[0] as String, c.env.session); true } catch (e: PgException) { false }
                } }
            "to_regtype" -> { arity(1); BCall(RegObjType.RegType, listOf(text(0)), true, name) { v, c -> try { (c.env as EngineSession).regObject("regtype", v[0] as String) } catch (e: PgException) { null } } }
            "to_regproc", "to_regprocedure" -> { arity(1); BCall(RegObjType.RegProc, listOf(text(0)), true, name) { v, c ->
                try { (c.env as EngineSession).regObject(if (name == "to_regproc") "regproc" else "regprocedure", v[0] as String) } catch (e: PgException) { if (e.sqlState == SqlState.UNDEFINED_FUNCTION) null else throw e } } }
            "to_regnamespace" -> { arity(1); BCall(RegObjType.RegNamespace, listOf(text(0)), true, name) { v, c -> try { (c.env as EngineSession).regObject("regnamespace", v[0] as String) } catch (e: PgException) { null } } }
            "to_regrole" -> { arity(1); BCall(RegObjType.RegRole, listOf(text(0)), true, name) { v, c -> try { (c.env as EngineSession).regObject("regrole", v[0] as String) } catch (e: PgException) { null } } }
            "obj_description", "col_description", "shobj_description" -> { if (args.size !in 1..2) noFn(name, args)
                val keyArgs = if (name == "col_description") listOf(a.coerce(args[0], Oid), a.coerce(args[1], Int4)) else listOf(a.coerce(args[0], Oid)) + (if (args.size == 2) listOf(text(1)) else emptyList())
                BCall(Text, keyArgs, true, name) { v, c ->
                    val s = c.env as EngineSession
                    val t = tableByOid(c, v[0] as Long)
                    val tsc = if (args.size == 2 && v[1] == "pg_ts_config") s.db.allTsConfigs().firstOrNull { s.db.oidOf(it) == (v[0] as Long) } else null
                    val cast = if (args.size == 2 && v[1] == "pg_cast") s.db.allCasts().firstOrNull { s.db.oidOf(it) == (v[0] as Long) } else null
                    val oper = if (args.size == 2 && v[1] == "pg_operator") s.db.allOperators().firstOrNull { s.db.oidOf(it) == (v[0] as Long) } else null
                    val coll = if (args.size == 2 && v[1] == "pg_collation") s.db.allCollations().firstOrNull { s.db.oidOf(it) == (v[0] as Long) } else null
                    val stat = if (args.size == 2 && v[1] == "pg_statistic_ext") s.db.allStatistics().firstOrNull { s.db.oidOf(it) == (v[0] as Long) } else null
                    val found: String? = when {
                        tsc != null -> s.db.comments["OBJECT_TSCONFIGURATION:" + s.db.oidOf(tsc)]
                        cast != null -> s.db.comments["OBJECT_CAST:" + s.db.oidOf(cast)]
                        oper != null -> s.db.comments["OBJECT_OPERATOR:" + s.db.oidOf(oper)]
                        coll != null -> s.db.comments["OBJECT_COLLATION:" + s.db.oidOf(coll)]
                        stat != null -> s.db.comments["OBJECT_STATISTIC_EXT:" + s.db.oidOf(stat)]
                        t == null -> null
                        name == "col_description" -> { val col = t.columns.indices.firstOrNull { t.attnum(it) == (v[1] as Int) }?.let { t.columns[it].name }; col?.let { s.db.comments["OBJECT_COLUMN:${t.name}.$it"] ?: s.db.comments["OBJECT_COLUMN:${t.schema}.${t.name}.$it"] } }
                        else -> s.db.comments["OBJECT_TABLE:${t.name}"] ?: s.db.comments["OBJECT_TABLE:${t.schema}.${t.name}"]
                    }
                    found ?: Catalogs.descriptionOf(s, v[0] as Long?, if (name == "col_description") "pg_class" else v.getOrNull(1) as String?, if (name == "col_description") v[1] as Int else 0, shared = name == "shobj_description")
                } }
            else -> null
        }
    }
}
