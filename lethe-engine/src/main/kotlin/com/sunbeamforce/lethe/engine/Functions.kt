// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import com.sunbeamforce.lethe.sql.Expr

/** The built-in scalar functions of the first slice. Aggregates arrive with M1.4 and answer 0A000 until then. */
internal object Functions {
    fun asciiLower(s: String): String { val b = StringBuilder(s.length); for (c in s) b.append(if (c in 'A'..'Z') c + 32 else c); return b.toString() }
    fun asciiUpper(s: String): String { val b = StringBuilder(s.length); for (c in s) b.append(if (c in 'a'..'z') c - 32 else c); return b.toString() }

    /** `substr(text, from [, count])` / `substring(text, from [, count])` by character positions. */
    private fun substrFn(a: Analyzer, name: String, args: List<Bound>): Bound {
        if (args.size !in 2..3) throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")
        fun text(i: Int) = a.coerce(args[i], Text)
        return BCall(Text, listOf(text(0)) + args.drop(1).map { a.coerce(it, Int4) }, true, name) { v, _ ->
            val cps = (v[0] as String).codePoints().toArray(); val from = (v[1] as Int)
            val start = maxOf(from, 1) - 1
            val end = if (v.size > 2) { val len = v[2] as Int; if (len < 0) throw PgException("22011", "negative substring length not allowed"); minOf(cps.size.toLong(), from.toLong() - 1 + len).toInt() } else cps.size
            if (start >= end || start >= cps.size) "" else String(cps, start, end - start)
        }
    }

    fun call(a: Analyzer, name: String, args: List<Bound>, ast: Expr.Call): Bound {
        if (!ast.withinGroup) Aggregates.requireWithinGroup(name, args.size)          // `mode(x)`, `rank(1)`: an ordered-set aggregate named without WITHIN GROUP is 42809, not an unknown function
        if (name in Enforcement.RESTRICTED_FUNCTIONS) PlScopes.session.get()?.enforce?.requireBuiltin(name)
        fun text(i: Int) = a.coerce(args[i], Text)
        /** A sequence argument: a name as text, or a regclass (what `'seq'::regclass` in a dumped column default produces). */
        fun seqArg(i: Int): Bound = if (a.strictSequences && args[i] is BConst && (args[i] as BConst).value is String) { RegClass.resolver.get()?.invoke((args[i] as BConst).value as String); text(i) } else if (args[i].type === RegClass) BCall(Text, listOf(args[i]), true, "regclass_name") { v, c -> c.env.relationDisplay(v[0] as Long) } else text(i)
        fun arity(n: Int) { if (args.size != n) throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist") }
        BitFunctions.call(a, name, args)?.let { return it }
        TimeTzFunctions.call(a, name, args)?.let { return it }
        MoneyFunctions.call(a, name, args)?.let { return it }
        XidFunctions.call(a, name, args)?.let { return it }
        LargeObjectFunctions.call(a, name, args)?.let { return it }
        GeometryFunctions.call(a, name, args)?.let { return it }
        XmlFunctions.call(a, name, args)?.let { return it }
        BinaryFunctions.call(a, name, args)?.let { return it }
        ArrayFunctions.call(a, name, args)?.let { return it }
        DateFunctions.call(a, name, args)?.let { return it }
        SystemFunctions.call(a, name, args)?.let { return it }
        NetworkFunctions.call(a, name, args)?.let { return it }
        RangeFunctions.call(a, name, args)?.let { return it }
        if (args.isNotEmpty() && args.take(2).any { it.type === Citext } && name in citextFunctions) citextFunction(a, name, args)?.let { return it }
        return when (name) {
            "lower" -> { arity(1); BCall(Text, listOf(text(0)), true, name) { v, _ -> asciiLower(v[0] as String) } }
            "upper" -> { arity(1); BCall(Text, listOf(text(0)), true, name) { v, _ -> asciiUpper(v[0] as String) } }
            "quote_literal", "quote_nullable" -> if (args.size == 1 && args[0].type !== UnknownType && !TypeSupport.isTextLike(args[0].type)) call(a, name, listOf(toText(a, args[0])), ast) else Library.call(a, name, args)!!
            "length", "char_length", "character_length" -> {
                if (args.size == 1 && args[0].type is CharType) return BCall(Int4, listOf(args[0]), true, name) { v, _ -> (v[0] as String).trimEnd(' ').let { it.codePointCount(0, it.length) } }
                if (args.size == 1 && args[0].type === TsVectorType) return BCall(Int4, listOf(args[0]), true, name) { v, _ -> (v[0] as TsVectorValue).lexemes.size }; arity(1); BCall(Int4, listOf(text(0)), true, name) { v, _ -> (v[0] as String).let { it.codePointCount(0, it.length) } } }
            "octet_length" -> { arity(1); BCall(Int4, listOf(text(0)), true, name) { v, _ -> (v[0] as String).toByteArray(Charsets.UTF_8).size } }
            "concat" -> if (args.isEmpty()) throw PgException(SqlState.UNDEFINED_FUNCTION, "function concat() does not exist") else BCall(Text, args.map { toText(a, it) }, false, name) { v, _ -> v.filterNotNull().joinToString("") }
            "nullif" -> {
                arity(2)
                val common = TypeSupport.commonType(args[0].type, args[1].type) ?: throw PgException(SqlState.UNDEFINED_FUNCTION, "function nullif(${TypeSupport.display(args[0].type)}, ${TypeSupport.display(args[1].type)}) does not exist")
                val t = if (common === UnknownType) Text else common
                BCall(t, listOf(a.coerce(args[0], t), a.coerce(args[1], t)), false, name) { v, _ -> if (v[0] != null && v[1] != null && TypeSupport.compare(v[0]!!, v[1]!!) == 0) null else v[0] }
            }
            "abs" -> {
                arity(1)
                val x = if (args[0].type === UnknownType) a.coerce(args[0], NumericType.UNCONSTRAINED) else args[0]
                if (!TypeSupport.isNumberLike(x.type)) throw PgException(SqlState.UNDEFINED_FUNCTION, "function abs(${TypeSupport.display(x.type)}) does not exist")
                BCall(x.type, listOf(x), true, name) { v, _ -> if (TypeSupport.compare(v[0]!!, zero(x.type)) < 0) Arithmetic.neg(x.type, v[0]!!) else v[0] }
            }
            "age" -> {
                if (args.size == 1) {
                    val x = a.coerce(args[0], if (args[0].type === Timestamp || args[0].type === Date) Timestamp else Timestamptz)
                    return BCall(Interval, listOf(x), true, name) { v, c ->
                        val z = c.env.session.timeZone
                        val today = Math.floorDiv(Timestamptz.toLocal(c.env.now().micros, z), Temporal.USECS_PER_DAY) * Temporal.USECS_PER_DAY
                        DateTimeOps.age(today, if (x.type === Timestamptz) Timestamptz.toLocal((v[0] as PgTimestamp).micros, z) else (v[0] as PgTimestamp).micros)
                    }
                }
                if (args.size != 2) arity(2)
                val ts = args.map { a.coerce(it, if (it.type === Date || it.type === Timestamp) Timestamp else if (it.type === UnknownType) Timestamp else Timestamptz) }
                BCall(Interval, ts, true, name) { v, c -> val z = c.env.session.timeZone
                    DateTimeOps.age(if (ts[0].type === Timestamptz) Timestamptz.toLocal((v[0] as PgTimestamp).micros, z) else (v[0] as PgTimestamp).micros, if (ts[1].type === Timestamptz) Timestamptz.toLocal((v[1] as PgTimestamp).micros, z) else (v[1] as PgTimestamp).micros) }
            }
            "date_trunc" -> {
                if (args.size == 2 && args[1].type === Interval) return BCall(Interval, listOf(text(0), args[1]), true, name) { v, _ -> DateTimeOps.truncInterval(v[0] as String, v[1] as PgInterval) }
                if (args.size == 3) {
                    val x = a.coerce(args[1], Timestamptz)
                    return BCall(Timestamptz, listOf(text(0), x, text(2)), true, name) { v, _ ->
                        val z = DateTimeOps.zone(v[2] as String); val m = (v[1] as PgTimestamp).micros
                        PgTimestamp(Timestamptz.toUtc(DateTimeOps.truncLocal(v[0] as String, Timestamptz.toLocal(m, z)), z, "timestamp"))
                    }
                }
                arity(2)
                val x = when (args[1].type) { Timestamp -> args[1]; Timestamptz -> args[1]; Date -> a.coerce(args[1], Timestamptz); UnknownType -> a.coerce(args[1], Timestamptz); else -> throw PgException(SqlState.UNDEFINED_FUNCTION, "function date_trunc(${TypeSupport.display(args[0].type)}, ${TypeSupport.display(args[1].type)}) does not exist") }
                val tz = x.type === Timestamptz
                BCall(x.type, listOf(text(0), x), true, name) { v, c -> val m = (v[1] as PgTimestamp).micros
                    if (!tz) PgTimestamp(DateTimeOps.truncLocal(v[0] as String, m))
                    else { val z = c.env.session.timeZone; PgTimestamp(Timestamptz.toUtc(DateTimeOps.truncLocal(v[0] as String, Timestamptz.toLocal(m, z)), z, "timestamp")) } }
            }
            "extract", "date_part" -> {
                arity(2)
                if (args[1].type === Interval || args[1].type === Time) {
                    val iv = args[1].type === Interval
                    return BCall(if (name == "extract") NumericType.UNCONSTRAINED else Float8, listOf(text(0), args[1]), true, name) { v, _ ->
                        val r = if (iv) DateTimeOps.extractInterval(v[0] as String, v[1] as PgInterval) else DateTimeOps.extractTime(v[0] as String, (v[1] as PgTime).micros)
                        if (name == "extract") r else ((r as PgNumeric.Finite).value.toDouble())
                    }
                }
                val x = when (args[1].type) { Timestamp, Timestamptz -> args[1]; Date -> a.coerce(args[1], Timestamp); UnknownType -> a.coerce(args[1], Timestamptz); else -> throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${TypeSupport.display(args[0].type)}, ${TypeSupport.display(args[1].type)}) does not exist") }
                val tz = x.type === Timestamptz
                val fromDate = args[1].type === Date
                BCall(if (name == "extract") NumericType.UNCONSTRAINED else Float8, listOf(text(0), x), true, name) { v, c ->
                    val m = (v[1] as PgTimestamp).micros; val z = c.env.session.timeZone
                    if (m == Long.MAX_VALUE || m == Long.MIN_VALUE) {          // an infinite timestamp: the monotonic fields are +-Infinity, the others NULL
                        val mono = (v[0] as String).lowercase() in setOf("epoch", "year", "years", "decade", "decades", "century", "centuries", "millennium", "millennia", "julian", "isoyear")
                        return@BCall if (!mono) null else if (name == "extract") (if (m > 0) PgNumeric.PositiveInfinity else PgNumeric.NegativeInfinity) else (if (m > 0) Double.POSITIVE_INFINITY else Double.NEGATIVE_INFINITY)
                    }
                    val r = if (fromDate && (v[0] as String).lowercase() == "epoch" && name == "extract") DateTimeOps.extract("epoch", m, null).let { PgNumeric.Finite((it as PgNumeric.Finite).value.setScale(0)) } else if (tz) DateTimeOps.extract(v[0] as String, Timestamptz.toLocal(m, z), m) else DateTimeOps.extract(v[0] as String, m, null)
                    if (name == "extract") r else ((r as PgNumeric.Finite).value.toDouble())
                }
            }
            "timezone" -> {
                arity(2)
                val x = when (args[1].type) { Timestamp, Timestamptz -> args[1]; UnknownType -> a.coerce(args[1], Timestamptz); else -> throw PgException(SqlState.UNDEFINED_FUNCTION, "function timezone(${TypeSupport.display(args[0].type)}, ${TypeSupport.display(args[1].type)}) does not exist") }
                if (x.type === Timestamptz) BCall(Timestamp, listOf(text(0), x), true, name) { v, _ -> PgTimestamp(Timestamptz.toLocal((v[1] as PgTimestamp).micros, DateTimeOps.zone(v[0] as String))) }
                else BCall(Timestamptz, listOf(text(0), x), true, name) { v, _ -> PgTimestamp(Timestamptz.toUtc((v[1] as PgTimestamp).micros, DateTimeOps.zone(v[0] as String), "timestamp")) }
            }
            "pg_advisory_lock", "pg_advisory_lock_shared", "pg_advisory_xact_lock", "pg_advisory_xact_lock_shared", "pg_try_advisory_lock", "pg_try_advisory_lock_shared", "pg_try_advisory_xact_lock", "pg_try_advisory_xact_lock_shared",
            "pg_advisory_unlock", "pg_advisory_unlock_shared" -> {
                val keyArgs = advisoryArgs(a, name, args)
                val shared = name.endsWith("_shared"); val xact = "_xact_" in name; val unlock = name.startsWith("pg_advisory_unlock"); val tryOnly = name.startsWith("pg_try")
                BCall(if (tryOnly || unlock) Bool else Void, keyArgs, true, name) { v, c ->
                    val key = if (v.size == 1) AdvisoryKey.of(v[0] as Long) else AdvisoryKey.of(v[0] as Int, v[1] as Int)
                    if (unlock) c.env.advisoryUnlock(key, shared) else { val got = c.env.advisoryLock(key, shared, xact, !tryOnly); if (tryOnly) got else Unit }
                }
            }
            "lethe_inject_fault" -> {
                if (args.size !in 1..3) throw PgException(SqlState.UNDEFINED_FUNCTION, "function lethe_inject_fault(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")
                val bound = listOf(a.coerce(args[0], Text)) + args.drop(1).mapIndexed { i, b -> a.coerce(b, if (i == 0) Text else Int4) }
                BCall(Void, bound, false, name) { v, c -> c.env.injectFault(v[0] as String, v.getOrNull(1) as String?, (v.getOrNull(2) as Int?) ?: 1); Unit }
            }
            "lethe_clear_faults" -> { arity(0); BCall(Void, emptyList(), false, name) { _, c -> c.env.clearFaults(); Unit } }
            "pg_sleep" -> { arity(1); BCall(Void, listOf(a.coerce(args[0], Float8)), true, name) { v, c -> c.env.sleep((v[0] as Double?) ?: 0.0); Unit } }
            "pg_notify" -> {
                arity(2)
                BCall(Void, listOf(a.coerce(args[0], Text), a.coerce(args[1], Text)), true, name) { v, c -> c.env.notify((v[0] as String?) ?: "", (v[1] as String?) ?: ""); Unit }
            }
            "pg_advisory_unlock_all" -> { arity(0); BCall(Void, emptyList(), false, name) { _, c -> c.env.advisoryUnlockAll(); Unit } }
            "pg_cancel_backend", "pg_terminate_backend" -> { arity(1); BCall(Bool, listOf(a.coerce(args[0], Int4)), true, name) { v, c -> c.env.cancelBackend(v[0] as Int, name == "pg_terminate_backend") } }
            "pg_backend_pid" -> { arity(0); BCall(Int4, emptyList(), false, name) { _, c -> c.env.pid } }
            "set_config" -> { arity(3); BCall(Text, listOf(text(0), text(1), a.coerce(args[2], Bool)), false, name) { v, c -> if (v[0] == null) null else c.env.setConfig(v[0] as String, (v[1] as String?) ?: "", v[2] == true) } }
            "to_regclass" -> { arity(1); BCall(RegClass, listOf(text(0)), true, name) { v, c -> try { (c.env as EngineSession).relationOid(v[0] as String) } catch (e: PgException) { null } } }
            "pg_get_partkeydef" -> { arity(1); BCall(Text, listOf(a.coerce(args[0], Oid)), true, name) { v, c ->
                val t = (c.env as EngineSession).db.allTables().firstOrNull { x -> (c.env as EngineSession).db.oidOf(x).toLong() == (v[0] as Number).toLong() }
                t?.partitionKey?.let { k -> "${k.strategy} (${k.columns.joinToString(", ") { t.columns[it].name }})" } } }
            "pg_get_expr" -> {
                if (args.size !in 2..3) arity(2)
                val pretty = args.size == 3
                BCall(Text, listOf(text(0)) + (if (pretty) listOf(a.coerce(args[2], Bool)) else emptyList()), true, name) { v, _ ->
                    val text = v[0] as String
                    if (pretty && v[1] == true) stripOuterParentheses(text) else text
                }
            }
            "format_type" -> { arity(2)
                if (args[0].type === Name) BCall(Text, listOf(args[0], a.coerce(args[1], Int4)), false, name) { v, c -> (v[0] as String?)?.let { n -> (c.env as EngineSession).resolveTypeName(n)?.let { t -> formatType(t.oid, v[1] as Int? ?: -1) } } }
                else BCall(Text, listOf(a.coerce(args[0], Oid), a.coerce(args[1], Int4)), false, name) { v, c -> if (v[0] == null) null else if ((v[0] as Long) >= 10000L) (c.env as EngineSession).regName("regtype", v[0] as Long) ?: formatType((v[0] as Long).toInt(), v[1] as Int? ?: -1) else formatType((v[0] as Long).toInt(), v[1] as Int? ?: -1).let { n -> if (n == "unknown" && (v[0] as Long) != 705L) RegistryTypes.typeName(PostgresVersion.default.major, v[0] as Long).takeIf { it != v[0].toString() }?.let { t -> if (t.startsWith("_")) t.drop(1) + "[]" else t } ?: n else if (n.startsWith("unknown[")) RegistryTypes.typeName(PostgresVersion.default.major, v[0] as Long).let { t -> if (t.startsWith("_")) t.drop(1) + "[]" else t } else n } } }
            "pg_table_is_visible" -> { arity(1); BCall(Bool, listOf(a.coerce(args[0], Oid)), true, name) { v, c -> c.env.relationVisible(v[0] as Long) } }
            "pg_type_is_visible", "pg_function_is_visible" -> { arity(1); BCall(Bool, listOf(a.coerce(args[0], Oid)), true, name) { _, _ -> true } }
            "pg_operator_is_visible", "pg_opclass_is_visible", "pg_opfamily_is_visible", "pg_collation_is_visible", "pg_conversion_is_visible", "pg_statistics_obj_is_visible",
            "pg_ts_config_is_visible", "pg_ts_dict_is_visible", "pg_ts_parser_is_visible", "pg_ts_template_is_visible" -> { arity(1); BCall(Bool, listOf(a.coerce(args[0], Oid)), true, name) { _, _ -> true } }
            "pg_relation_is_publishable" -> { arity(1); BCall(Bool, listOf(a.coerce(args[0], Oid)), true, name) { _, _ -> false } }
            "pg_tablespace_location" -> { arity(1); BCall(Text, listOf(a.coerce(args[0], Oid)), true, name) { _, _ -> "" } }
            "merge_action" -> if (PostgresVersion.default.major < 17) throw PgException(SqlState.UNDEFINED_FUNCTION, "function merge_action() does not exist") else { arity(0)
                val holder = a.mergeAction ?: throw PgException(SqlState.SYNTAX_ERROR, "MERGE_ACTION() can only be used in the RETURNING list of a MERGE command")
                BCall(Text, emptyList(), false, name) { _, _ -> holder[0] } }
            "pg_get_userbyid" -> { arity(1); BCall(Text, listOf(a.coerce(args[0], Oid)), true, name) { v, c -> when (v[0] as Long) { 10L -> c.env.userName; 6171L -> "pg_database_owner"; else -> (c.env as EngineSession).db.roleNameOf(v[0] as Long) ?: "unknown (OID=${v[0]})" } } }
            "obj_description", "col_description", "shobj_description" -> BCall(Text, args.map { if (it.type === UnknownType) a.coerce(it, Text) else it }, false, name) { _, _ -> null }
            "has_table_privilege", "has_server_privilege", "has_foreign_data_wrapper_privilege", "has_schema_privilege", "has_database_privilege", "has_column_privilege", "has_sequence_privilege", "has_function_privilege", "has_any_column_privilege", "has_type_privilege", "has_language_privilege" ->
                BCall(Bool, args.map { if (it.type === UnknownType) a.coerce(it, Text) else it }, false, name) { v, c -> (c.env as EngineSession).grants.hasPrivilege(name, v.toList()) }
            "acldefault" -> { arity(2); BCall(ArrayType(AclItem), listOf(a.coerce(args[0], Text), a.coerce(args[1], Oid)), true, name) { v, c -> (c.env as EngineSession).grants.aclDefault(v[0] as String, v[1] as Long) } }
            "makeaclitem" -> { arity(4); BCall(AclItem, listOf(a.coerce(args[0], Oid), a.coerce(args[1], Oid), a.coerce(args[2], Text), a.coerce(args[3], Bool)), true, name) { v, c -> (c.env as EngineSession).grants.makeAclItem(v[0] as Long, v[1] as Long, v[2] as String, v[3] as Boolean) } }
            "has_tablespace_privilege" -> BCall(Bool, args.map { if (it.type === UnknownType) a.coerce(it, Text) else it }, false, name) { _, _ -> true }
            "pg_encoding_to_char" -> { arity(1); BCall(Text, listOf(a.coerce(args[0], Int4)), true, name) { _, _ -> "UTF8" } }
            "current_setting" -> { if (args.size !in 1..2) arity(1); BCall(Text, listOf(text(0)) + (if (args.size == 2) listOf(a.coerce(args[1], Bool)) else emptyList()), true, name) { v, c -> (c.env as EngineSession).enforce.requireExamine(v[0] as String); (c.env as EngineSession).settingsSnapshot()[(v[0] as String).lowercase()] ?: if (v.getOrNull(1) == true) null else throw PgException(SqlState.UNDEFINED_OBJECT, "unrecognized configuration parameter \"${v[0]}\"") } }
            "pg_get_indexdef" -> { if (args.size != 1 && args.size != 3) arity(1); BCall(Text, listOf(a.coerce(args[0], Oid)) + (if (args.size == 3) listOf(a.coerce(args[1], Int4), a.coerce(args[2], Bool)) else emptyList()), true, name) { v, c -> (c.env as EngineSession).indexDefinition(v[0] as Long, if (v.size == 3) v[1] as Int else 0, v.size == 3 && v[2] == true) } }
            "pg_describe_object" -> { arity(3); BCall(Text, listOf(a.coerce(args[0], Oid), a.coerce(args[1], Oid), a.coerce(args[2], Int4)), true, name) { v, c ->
                if (v[0] == null || v[1] == null) null else (c.env as EngineSession).describeObject(v[0] as Long, v[1] as Long, v[2] as Int? ?: 0) } }
            "pg_get_triggerdef" -> { if (args.size !in 1..2) arity(1); BCall(Text, listOf(a.coerce(args[0], Oid)) + (if (args.size == 2) listOf(a.coerce(args[1], Bool)) else emptyList()), true, name) { v, c -> (c.env as EngineSession).triggerDefinition(v[0] as Long, v.size == 2 && v[1] == true) } }
            "pg_get_constraintdef" -> { if (args.isEmpty() || args.size > 2) arity(1); BCall(Text, listOf(a.coerce(args[0], Oid)) + (if (args.size == 2) listOf(a.coerce(args[1], Bool)) else emptyList()), true, name) { v, c -> (c.env as EngineSession).constraintDefinition(v[0] as Long, v.size == 2 && v[1] == true) } }
            "current_schemas" -> { arity(1); BCall(ArrayType(Text), listOf(a.coerce(args[0], Bool)), true, name) { v, c -> c.env.currentSchemas(v[0] as Boolean) } }
            "like_escape" -> {
                arity(2)
                BCall(Text, listOf(text(0), text(1)), true, name) { v, _ ->
                    val p = v[0] as String; val esc = v[1] as String
                    val sb = StringBuilder(); var i = 0
                    while (i < p.length) {
                        val c = p[i]
                        when {
                            esc.isNotEmpty() && c == esc[0] && i + 1 < p.length -> { sb.append('\\').append(p[i + 1]); i++ }
                            c == '\\' -> sb.append("\\\\")
                            else -> sb.append(c)
                        }
                        i++
                    }
                    sb.toString()
                }
            }
            "round", "trunc" -> {
                if (args.size !in 1..2) arity(1)
                val x = if (args[0].type === UnknownType) a.coerce(args[0], NumericType.UNCONSTRAINED) else args[0]
                val digits = if (args.size == 2) a.coerce(args[1], Int4) else null
                val round = name == "round"
                if (x.type is NumericType) BCall(NumericType.UNCONSTRAINED, listOfNotNull(x, digits), true, name) { v, _ ->
                    when (val n = v[0] as PgNumeric) { is PgNumeric.Finite -> PgNumeric.Finite(n.value.setScale(if (digits == null) 0 else v[1] as Int, if (round) java.math.RoundingMode.HALF_UP else java.math.RoundingMode.DOWN).let { r -> if (r.scale() < 0) r.setScale(0) else r }); else -> n }
                }
                else {
                    if (digits != null) throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${TypeSupport.display(x.type)}, integer) does not exist")
                    val f = a.coerce(x, Float8)
                    BCall(Float8, listOf(f), true, name) { v, _ -> val d = v[0] as Double; if (round) Math.rint(d) else if (d < 0) Math.ceil(d) else Math.floor(d) }
                }
            }
            "ceil", "ceiling", "floor" -> {
                arity(1)
                val x = if (args[0].type === UnknownType) a.coerce(args[0], NumericType.UNCONSTRAINED) else args[0]
                val up = name != "floor"
                if (x.type is NumericType) BCall(NumericType.UNCONSTRAINED, listOf(x), true, name) { v, _ -> when (val n = v[0] as PgNumeric) { is PgNumeric.Finite -> PgNumeric.Finite(n.value.setScale(0, if (up) java.math.RoundingMode.CEILING else java.math.RoundingMode.FLOOR)); else -> n } }
                else { val f = a.coerce(x, Float8); BCall(Float8, listOf(f), true, name) { v, _ -> if (up) Math.ceil(v[0] as Double) else Math.floor(v[0] as Double) } }
            }
            "greatest", "least" -> {
                var common: PgType = UnknownType
                for (x in args) common = TypeSupport.commonType(common, x.type) ?: throw PgException(SqlState.DATATYPE_MISMATCH, "$name types ${TypeSupport.display(common)} and ${TypeSupport.display(x.type)} cannot be matched")
                val t = if (common === UnknownType) Text else common
                BCall(t, args.map { a.coerce(it, t) }, false, name) { v, _ -> v.filterNotNull().let { l -> if (l.isEmpty()) null else if (name == "greatest") l.reduce { x, y -> if (TypeSupport.compare(x, y) >= 0) x else y } else l.reduce { x, y -> if (TypeSupport.compare(x, y) <= 0) x else y } } }
            }
            "replace" -> { arity(3); BCall(Text, listOf(text(0), text(1), text(2)), true, name) { v, _ -> if ((v[1] as String).isEmpty()) v[0] else (v[0] as String).replace(v[1] as String, v[2] as String) } }
            "substring" -> if (args.size == 3 && args.all { TypeSupport.isTextLike(it.type) || it.type === UnknownType }) {
                // substring(text similar pattern escape e): the part between the escape-and-quote markers, or the whole match without markers
                val ta = args.map { a.coerce(it, Text) }
                BCall(Text, ta, true, name) { v, _ ->
                    val esc = (v[2] as String).firstOrNull() ?: '\\'
                    var n = 0
                    val marker = "$esc\""
                    val marked = StringBuilder().also { sb -> var i = 0; val src = v[1] as String
                        while (i < src.length) { if (src.startsWith(marker, i)) { sb.append(if (n++ % 2 == 0) '\u0001' else '\u0002'); i += marker.length } else { sb.append(src[i]); i++ } } }.toString()
                    val regex = Library.similarToRegex(marked, v[2] as String).replace("\u0001", "(").replace("\u0002", ")")
                    val m = java.util.regex.Pattern.compile(regex, java.util.regex.Pattern.DOTALL).matcher(v[0] as String)
                    if (!m.find()) null else if (m.groupCount() >= 1) m.group(1) else m.group()
                }
            } else if (args.size == 2 && (TypeSupport.isTextLike(args[1].type) || args[1].type === UnknownType)) {
                // substring(text from pattern): the first parenthesized group of the first match, or the whole match without a group
                BCall(Text, listOf(text(0), text(1)), true, name) { v, _ -> val m = Regex.pattern(v[1] as String, false).matcher(v[0] as String); if (!m.find()) null else if (m.groupCount() >= 1) m.group(1) else m.group() }
            } else substrFn(a, name, args)
            "substr" -> substrFn(a, name, args)
            "btrim", "ltrim", "rtrim", "trim" -> {
                if (args.size !in 1..2) arity(1)
                BCall(Text, args.map { a.coerce(it, Text) }, true, name) { v, _ ->
                    val s = v[0] as String; val chars = if (v.size > 1) v[1] as String else " "
                    var lo = 0; var hi = s.length
                    if (name != "rtrim") while (lo < hi && s[lo] in chars) lo++
                    if (name != "ltrim") while (hi > lo && s[hi - 1] in chars) hi--
                    s.substring(lo, hi)
                }
            }
            "concat_ws" -> { if (args.isEmpty()) arity(2); BCall(Text, args.mapIndexed { i, b -> if (i == 0) a.coerce(b, Text) else toText(a, b) }, false, name) { v, _ -> if (v[0] == null) null else v.drop(1).filterNotNull().joinToString(v[0] as String) } }
            "strpos", "position" -> { arity(2); BCall(Int4, listOf(text(0), text(1)), true, name) { v, _ -> (v[0] as String).indexOf(v[1] as String).let { if (it < 0) 0 else (v[0] as String).codePointCount(0, it) + 1 } } }
            "left", "right" -> { arity(2); BCall(Text, listOf(text(0), a.coerce(args[1], Int4)), true, name) { v, _ -> val s = v[0] as String; val n = v[1] as Int; val cp = s.codePointCount(0, s.length)
                val k = if (n >= 0) minOf(n, cp) else maxOf(cp + n, 0); if (name == "left") s.substring(0, s.offsetByCodePoints(0, k)) else s.substring(s.offsetByCodePoints(0, cp - k)) } }
            "lpad", "rpad" -> { if (args.size !in 2..3) arity(2); BCall(Text, listOf(text(0), a.coerce(args[1], Int4)) + (if (args.size > 2) listOf(text(2)) else emptyList()), true, name) { v, _ ->
                val s = v[0] as String; val n = v[1] as Int; val fill = if (v.size > 2) v[2] as String else " "; val cp = s.codePointCount(0, s.length)
                if (n <= cp) s.substring(0, s.offsetByCodePoints(0, maxOf(n, 0))) else if (fill.isEmpty()) s else { val pad = StringBuilder(); while (pad.codePointCount(0, pad.length) < n - cp) pad.append(fill); val p = pad.substring(0, pad.offsetByCodePoints(0, n - cp)); if (name == "lpad") p + s else s + p } } }
            "split_part" -> { arity(3); BCall(Text, listOf(text(0), text(1), a.coerce(args[2], Int4)), true, name) { v, _ -> val n = v[2] as Int; if (n == 0) throw PgException(SqlState.INVALID_PARAMETER_VALUE, "field position must not be zero"); val parts = if ((v[1] as String).isEmpty()) listOf(v[0] as String) else (v[0] as String).split(v[1] as String); (if (n > 0) parts.getOrNull(n - 1) else parts.getOrNull(parts.size + n)) ?: "" } }
            "initcap" -> { arity(1); BCall(Text, listOf(text(0)), true, name) { v, _ -> val sb = StringBuilder(); var start = true; for (c in v[0] as String) { if (c.isLetterOrDigit() && c.code < 128) { sb.append(if (start) c.uppercaseChar() else c.lowercaseChar()); start = false } else { sb.append(c); start = true } }; sb.toString() } }
            "normalize" -> { if (args.size !in 1..2) arity(1); BCall(Text, args.indices.map { text(it) }, true, name) { v, _ ->
                val form = if (v.size > 1) (v[1] as String).uppercase() else "NFC"
                val f = when (form) { "NFC" -> java.text.Normalizer.Form.NFC; "NFD" -> java.text.Normalizer.Form.NFD; "NFKC" -> java.text.Normalizer.Form.NFKC; "NFKD" -> java.text.Normalizer.Form.NFKD
                    else -> throw PgException(SqlState.INVALID_PARAMETER_VALUE, "invalid normalization form: ${v[1]}") }
                java.text.Normalizer.normalize(v[0] as String, f) } }
            "enum_first", "enum_last" -> { arity(1); val et = args[0].type as? EnumType ?: throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${TypeSupport.display(args[0].type)}) does not exist"); BCall(et, args, false, name) { _, _ -> if (name == "enum_first") et.values().first() else et.values().last() } }
            "enum_range" -> { if (args.size !in 1..2) arity(1); val et = args[0].type as? EnumType ?: (args.getOrNull(1)?.type as? EnumType) ?: throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")
                BCall(ArrayType(et), args.map { a.coerce(it, et) }, false, name) { v, _ -> val all = et.values()
                    if (v.size == 1) all else { val lo = v[0] as EnumValue?; val hi = v[1] as EnumValue?; all.filter { (lo == null || it >= lo) && (hi == null || it <= hi) } } } }
            "reverse" -> { arity(1); BCall(Text, listOf(text(0)), true, name) { v, _ -> StringBuilder(v[0] as String).reverse().toString() } }
            "md5" -> { arity(1); BCall(Text, listOf(text(0)), true, name) { v, _ -> java.security.MessageDigest.getInstance("MD5").digest((v[0] as String).toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) } } }
            "repeat" -> { arity(2); BCall(Text, listOf(text(0), a.coerce(args[1], Int4)), true, name) { v, _ -> (v[0] as String).repeat(maxOf(0, v[1] as Int)) } }
            "pg_get_serial_sequence" -> { arity(2); BCall(Text, listOf(text(0), text(1)), true, name) { v, c -> c.env.serialSequence(v[0] as String, v[1] as String) } }
            // the SQL value functions: the transaction's start, as a date or a local (zone-less) timestamp or time in the session's time zone
            "pg_typeof" -> { arity(1); val shown = TypeSupport.display(args[0].type); BCall(Text, listOf(args[0]), false, name) { _, _ -> shown } }
            "current_date", "localtimestamp", "localtime" -> {
                arity(0)
                val nowB = BCall(Timestamptz, emptyList(), false, "now") { _, c -> c.env.now() }
                BCast(nowB, Timestamptz, when (name) { "current_date" -> Date; "localtimestamp" -> Timestamp; else -> Time })
            }
            "now", "transaction_timestamp" -> { arity(0); BCall(Timestamptz, emptyList(), false, name) { _, c -> c.env.now() } }
            "statement_timestamp" -> { arity(0); BCall(Timestamptz, emptyList(), false, name) { _, c -> c.env.statementTime() } }
            "clock_timestamp" -> { arity(0); BCall(Timestamptz, emptyList(), false, name) { _, c -> c.env.clockTime() } }
            "nextval" -> { arity(1); BCall(Int8, listOf(seqArg(0)), true, name) { v, c -> c.env.nextval(v[0] as String) } }
            "currval" -> { arity(1); BCall(Int8, listOf(seqArg(0)), true, name) { v, c -> c.env.currval(v[0] as String) } }
            "setval" -> { if (args.size !in 2..3) arity(2); BCall(Int8, listOf(seqArg(0), a.coerce(args[1], Int8)) + (if (args.size == 3) listOf(a.coerce(args[2], Bool)) else emptyList()), true, name) { v, c -> if (v.size == 3) c.env.setval(v[0] as String, v[1] as Long, v[2] as Boolean) else c.env.setval(v[0] as String, v[1] as Long) } }
            "version" -> { arity(0); BCall(Text, emptyList(), false, name) { _, c -> "PostgreSQL ${(c.env as EngineSession).engine.version.text} (Lethe) on Java" } }
            "current_schema" -> { arity(0); BCall(Name, emptyList(), false, name) { _, c -> c.env.currentSchema() } }
            "current_database" -> { arity(0); BCall(Name, emptyList(), false, name) { _, c -> c.env.databaseName } }
            "current_user", "user", "current_role" -> { arity(0); BCall(Name, emptyList(), false, name) { _, c -> c.env.currentUserName() } }
            "session_user" -> { arity(0); BCall(Name, emptyList(), false, name) { _, c -> c.env.sessionUserName() } }
            else -> Library.call(a, name, args) ?: MathFunctions.call(a, name, args) ?: JsonOps.call(a, name, args) ?: ExtensionFunctions.call(a, name, args) ?: TextSearchSql.call(a, name, args) ?: LongTailFunctions.call(a, name, args) ?: Trigrams.call(a, name, args) ?: Hstores.call(a, name, args) ?: Ltrees.call(a, name, args) ?: Unaccent.call(a, name, args) ?: typeNamedCall(a, name, args) ?: run { if (RecordFunctions.handles(name)) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "could not determine row type for result of $name"); null } ?: throw (if (registryHasSignature(name, args))
                PgException(SqlState.FEATURE_NOT_SUPPORTED, "function $name(${args.joinToString(", ") { TypeSupport.display(it.type) }}) is not supported by Lethe yet").also { it.hint = "PostgreSQL ${PostgresVersion.default.major} has this function; it is listed in pg_proc." }
            else PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist"))
        }
    }

    /** Whether PostgreSQL has a function of this name that takes these arguments (an untyped literal takes any type; a type the registry names that Lethe has no object for matches anything). */
    private fun registryHasSignature(name: String, args: List<Bound>): Boolean {
        val major = PostgresVersion.default.major
        return RegistryTypes.functionsNamed(major, name).any { f ->
            val declared = f.text("proargtypes").orEmpty().split(' ').filter { it.isNotEmpty() }.map { it.toLong() }
            val variadic = f.text("provariadic").let { it != null && it != "0" }
            if (declared.size != args.size && !(variadic && args.size >= declared.size - 1)) return@any false
            args.indices.all { i ->
                val want = PgTypes.byOid((declared.getOrNull(i) ?: declared.last()).toInt())
                val have = args[i].type
                want == null || have === UnknownType || have.oid == want.oid || TypeSupport.implicitlyCastable(have, want)
            }
        }
    }

    /** A type's name used as a function, `date('2024-01-02')` or `json(x)`: the same as casting to it (PostgreSQL's function-style cast). */
    private fun typeNamedCall(a: Analyzer, name: String, args: List<Bound>): Bound? {
        if (args.size != 1) return null
        val t = try { TypeSupport.resolve(com.sunbeamforce.lethe.sql.TypeRef(name)) } catch (e: PgException) { return null }
        return a.cast(args[0], t)
    }

    fun formatType(oid: Int, typmod: Int): String = when (oid) {
        22 -> "int2vector"; 30 -> "oidvector"; 16 -> "boolean"; 17 -> "bytea"; 18 -> "\"char\""; 19 -> "name"; 20 -> "bigint"; 21 -> "smallint"; 23 -> "integer"; 25 -> "text"; 26 -> "oid"; 700 -> "real"; 701 -> "double precision"; 1082 -> "date"
        1083 -> "time without time zone"; 1114 -> "timestamp without time zone"; 1184 -> "timestamp with time zone"; 1186 -> "interval"; 2950 -> "uuid"; 2205 -> "regclass"; 3802 -> "jsonb"; 114 -> "json"
        1043 -> if (typmod >= 4) "character varying(${typmod - 4})" else "character varying"
        1042 -> if (typmod >= 4) "character(${typmod - 4})" else "character"
        1700 -> if (typmod >= 4) { val t = typmod - 4; "numeric(${t shr 16},${t and 0xFFFF})" } else "numeric"
        790 -> "money"; 3220 -> "pg_lsn"; 28 -> "xid"; 5069 -> "xid8"; 5038 -> "pg_snapshot"; 2970 -> "txid_snapshot"; 2283 -> "anyelement"; 2277 -> "anyarray"; 2776 -> "anynonarray"; 5077 -> "anycompatible"; 5078 -> "anycompatiblearray"; 5079 -> "anycompatiblenonarray"; 142 -> "xml"; 600 -> "point"; 601 -> "lseg"; 603 -> "box"; 628 -> "line"; 718 -> "circle"; 602 -> "path"; 604 -> "polygon"; 2206 -> "regtype"; 4089 -> "regnamespace"; 4096 -> "regrole"; 24 -> "regproc"; 2202 -> "regprocedure"; 2203 -> "regoper"; 2204 -> "regoperator"
        1266 -> if (typmod >= 0) "time($typmod) with time zone" else "time with time zone"
        1560 -> if (typmod >= 0) "bit($typmod)" else "bit"; 1562 -> if (typmod >= 0) "bit varying($typmod)" else "bit varying"
        9_000_001 -> "citext"; 9_000_003 -> "hstore"; 9_000_005 -> "ltree"; 9_000_007 -> "lquery"; 9_000_009 -> "ltxtquery"; 3904 -> "int4range"; 3906 -> "numrange"; 3908 -> "tsrange"; 3910 -> "tstzrange"; 3912 -> "daterange"; 3926 -> "int8range"; 4451 -> "int4multirange"; 4532 -> "nummultirange"; 4533 -> "tsmultirange"; 4534 -> "tstzmultirange"; 4535 -> "datemultirange"; 4536 -> "int8multirange"
        else -> ArrayType.byOid(oid)?.let { formatType(it.element.oid, -1) + "[]" } ?: "unknown"
    }

    /** One bigint key, or two int4 keys; only implicit conversions apply (an integer or an untyped literal), so a numeric argument has no matching function as in Postgres. */
    private fun advisoryArgs(a: Analyzer, name: String, args: List<Bound>): List<Bound> {
        fun noFn(): Nothing = throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")
        return when (args.size) {
            1 -> { if (args[0].type !== UnknownType && !TypeSupport.isInteger(args[0].type)) noFn(); listOf(a.coerce(args[0], Int8)) }
            2 -> { if (args.any { it.type !== UnknownType && it.type !== Int2 && it.type !== Int4 }) noFn(); args.map { a.coerce(it, Int4) } }
            else -> noFn()
        }
    }

    private val citextFunctions = setOf("strpos", "replace", "split_part")

    /** The case-insensitive versions the citext extension gives these string functions. */
    private fun citextFunction(a: Analyzer, name: String, args: List<Bound>): Bound? {
        fun t(i: Int) = a.coerce(args[i], Text)
        return when (name) {
            "strpos" -> if (args.size == 2) BCall(Int4, listOf(t(0), t(1)), true, name) { v, _ -> (asciiLower(v[0] as String)).indexOf(asciiLower(v[1] as String)).let { if (it < 0) 0 else (v[0] as String).codePointCount(0, it) + 1 } } else null
            "replace" -> if (args.size == 3) BCall(Text, listOf(t(0), t(1), t(2)), true, name) { v, _ ->
                val s = v[0] as String; val from = v[1] as String
                (if (from.isEmpty()) s else java.util.regex.Pattern.compile(java.util.regex.Pattern.quote(from), java.util.regex.Pattern.CASE_INSENSITIVE).matcher(s).replaceAll(java.util.regex.Matcher.quoteReplacement(v[2] as String))) } else null
            "split_part" -> if (args.size == 3) BCall(Text, listOf(t(0), t(1), a.coerce(args[2], Int4)), true, name) { v, _ ->
                val s = v[0] as String; val d = v[1] as String; val n = v[2] as Int
                val parts = if (d.isEmpty()) listOf(s) else java.util.regex.Pattern.compile(java.util.regex.Pattern.quote(d), java.util.regex.Pattern.CASE_INSENSITIVE).split(s, -1).toList()
                val idx = if (n > 0) n - 1 else parts.size + n
                (parts.getOrNull(idx) ?: "") } else null
            else -> null
        }
    }

    private fun zero(t: PgType): Any = when (t) { Int2 -> 0.toShort(); Int4 -> 0; Int8 -> 0L; Float4 -> 0f; Float8 -> 0.0; else -> PgNumeric.Finite(java.math.BigDecimal.ZERO) }

    /** `concat` accepts any type: values go through their text output. */
    private fun toText(a: Analyzer, b: Bound): Bound = if (b.type === Text || b.type === UnknownType) a.coerce(b, Text) else BCast(b, b.type, Text)

/** `pg_get_expr(..., true)` leaves out the parentheses around a whole expression. */
internal fun stripOuterParentheses(text: String): String {
    if (!text.startsWith("(") || !text.endsWith(")")) return text
    var depth = 0
    var quoted = false
    for ((index, ch) in text.withIndex()) {
        if (ch == '\'') quoted = !quoted
        if (quoted) continue
        if (ch == '(') depth++
        if (ch == ')') depth--
        if (depth == 0 && index < text.length - 1) return text
    }
    return text.substring(1, text.length - 1)
}

}
