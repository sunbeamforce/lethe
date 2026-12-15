// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import com.sunbeamforce.lethe.sql.Json
import com.sunbeamforce.lethe.sql.ParseOutcome
import com.sunbeamforce.lethe.sql.PgQuery
import com.sunbeamforce.lethe.sql.Statement

/** One parameter of a user-defined function ([mode] is IN, OUT, INOUT, VARIADIC or TABLE). */
internal class FnParam(val name: String?, val type: PgType, val mode: String, val default: com.sunbeamforce.lethe.sql.Expr?)

internal enum class ReturnKind { SCALAR, VOID, SET_SCALAR, SET_ROWS, TRIGGER }

/** A function or procedure stored in the database. */
internal class UserFunction(var schema: String, var name: String, val params: List<FnParam>, val returnKind: ReturnKind, val returnType: PgType?, val columns: List<Pair<String, PgType>>,
                            val language: String, val body: String, var strict: Boolean, var volatility: String, val procedure: Boolean,
                            /** The parsed statements of a `BEGIN ATOMIC` or `RETURN expr` body (then [body] is empty). */ val sqlBody: List<Statement>? = null) : AclHolder {
    /** The transaction that created the function while it is not known to have committed (see Table.createdBy). */
    @Volatile var createdBy = 0L
    /** The owning role (empty until recorded) and `SECURITY DEFINER`. */
    @Volatile override var owner: String = ""
    @Volatile override var acl: List<AclEntry>? = null
    @Volatile var securityDefiner = false
    /** `SET name = value` clauses (a null value is not allowed here): applied for the length of each call and then undone. */
    @Volatile var config: List<Pair<String, String>> = emptyList()
    var program: PlProgram? = null
    val inputParams: List<FnParam> get() = params.filter { it.mode == "IN" || it.mode == "INOUT" || it.mode == "VARIADIC" }
    /** True when a parameter, the result or a result column is `anyelement`, `anyarray` or one of the other types the real types of which come from the call. Such a function never runs itself, only its instances. */
    val polymorphic: Boolean get() = params.any { it.type is PseudoType } || returnType is PseudoType || columns.any { it.second is PseudoType }
    private val instances = java.util.concurrent.ConcurrentHashMap<String, UserFunction>()

    /** The copy of this polymorphic function for one set of real types: [elem] stands for `anyelement` and the `anyarray` element, [compat] for `anycompatible`. */
    fun instantiate(elem: PgType?, compat: PgType?): UserFunction = instances.getOrPut("${elem?.let { TypeSupport.display(it) }}/${compat?.let { TypeSupport.display(it) }}") {
        fun subst(t: PgType): PgType = when (t) {
            PseudoTypes.AnyElement, PseudoTypes.AnyNonArray -> elem!!
            PseudoTypes.AnyArray -> ArrayType(elem!!)
            PseudoTypes.AnyCompatible, PseudoTypes.AnyCompatibleNonArray -> compat!!
            PseudoTypes.AnyCompatibleArray -> ArrayType(compat!!)
            else -> t
        }
        UserFunction(schema, name, params.map { FnParam(it.name, subst(it.type), it.mode, it.default) }, returnKind, returnType?.let(::subst), columns.map { it.first to subst(it.second) }, language, body, strict, volatility, procedure, sqlBody).also { it.createdBy = createdBy; it.owner = owner; it.acl = acl; it.securityDefiner = securityDefiner; it.config = config }
    }
    val signature: String get() = inputParams.joinToString(",") { it.type.name }
}

/** A variable slot of a PL/pgSQL function ("datum"): a scalar variable, a record, an unnamed row of INTO targets, or a field of a record. */
internal class PlDatum(val kind: Kind, val name: String?, val type: PgType?, val lineno: Int, val defaultExpr: String?, val isConst: Boolean, val parent: Int, val fieldName: String?, val fields: List<Pair<String, Int>>,
              /** A bound cursor variable: its query, and the row datum that holds its parameters (-1 for none). */ val cursorQuery: String? = null, val cursorArgRow: Int = -1, val cursorOptions: Int = 0) {
    enum class Kind { VAR, REC, ROW, RECFIELD }
}

/** A record value (`FOR r IN SELECT ...`, `NEW`, `OLD`): column names and types with the values of one row. */
internal class PlRecord(val columns: List<Pair<String, PgType>>, val values: Array<Any?>) : AbstractList<Any?>() {
    override val size: Int get() = values.size
    override fun get(index: Int): Any? = values[index]
}

/** The parsed form of a PL/pgSQL function body, with the statements compiled so far cached. */
internal class PlProgram(val datums: List<PlDatum>, val action: Json, val newSlot: Int = -1, val oldSlot: Int = -1) {
    /** Variables declared with a composite type (rewritten to `record` for the parser): name to type. */
    var composites: Map<String, RecordType> = emptyMap()
    fun indexOf(name: String, lineno: Int): Int = datums.indices.lastOrNull { i -> datums[i].name == name && datums[i].kind != PlDatum.Kind.ROW && datums[i].lineno <= lineno } ?: -1
}

/** The values of a running function's variables. */
internal class PlFrame(val fn: UserFunction?, val program: PlProgram) {
    val values = arrayOfNulls<Any?>(program.datums.size)
    var rowCount = 0L
    val resultRows = ArrayList<Array<Any?>>()
    var returned = false
    var currentException: PgException? = null
    var trigger: TriggerInfo? = null
}

/** What the analyzer needs to turn a name inside a PL/pgSQL statement into the variable it denotes. */
internal class PlScope(val frame: PlFrame, val lineno: Int, val functionName: String?) {
    fun lookup(qualifier: String?, name: String): Bound? {
        val p = frame.program
        if (qualifier != null && qualifier != functionName) {
            val ri = p.indexOf(qualifier, lineno)
            if (ri < 0 || p.datums[ri].kind != PlDatum.Kind.REC) return lookup(null, name)         // a block label or function name qualifies a variable: the name alone finds it
            val rec = frame.values[ri] as? PlRecord
            val cols = rec?.columns ?: (p.datums[ri].type as? RecordType)?.fields ?: return BPlField(ri, name, Text)        // not assigned yet: reads null (Postgres errors that the record is not assigned)
            val ci = cols.indexOfFirst { it.first == name }
            if (ci < 0) return null
            return BPlField(ri, name, cols[ci].second)
        }
        val i = p.indexOf(name, lineno)
        if (i < 0) return if (frame.trigger != null && name in TriggerInfo.names) BPlTrigger(name, if (name == "tg_nargs") Int4 else if (name == "tg_relid") Oid else if (name == "tg_argv") ArrayType(Text) else Text) else null
        val d = p.datums[i]
        return when (d.kind) { PlDatum.Kind.VAR -> BPlVar(i, d.type ?: Text); PlDatum.Kind.REC -> BPlVar(i, (frame.values[i] as? PlRecord)?.let { r -> RecordType(r.columns) } ?: (d.type as? RecordType) ?: RecordType(emptyList())); else -> null }        // a bare record (NEW, OLD) is the record value itself
    }

    /** `$n`: the n-th argument of the running function. */
    fun parameter(n: Int): Bound? {
        val fn = frame.fn ?: return null
        var k = 0
        for ((i, p) in fn.params.withIndex()) if (p.mode == "IN" || p.mode == "INOUT" || p.mode == "VARIADIC") { k++; if (k == n) return if (i < frame.program.datums.size) BPlVar(i, p.type) else null }
        return null
    }
}

/** A PL/pgSQL variable read inside an SQL expression. */
internal class BPlVar(val slot: Int, type: PgType) : Bound(type) {
    override fun eval(row: Array<Any?>, ctx: EvalContext): Any? = ctx.env.plFrame().values[slot]
}

/** A TG_* variable of the running trigger function. */
internal class BPlTrigger(val name: String, type: PgType) : Bound(type) {
    override fun eval(row: Array<Any?>, ctx: EvalContext): Any? = ctx.env.plFrame().trigger?.valueOf(name)
}

/** `record.field` read inside an SQL expression. */
internal class BPlField(val slot: Int, val field: String, type: PgType) : Bound(type) {
    override fun eval(row: Array<Any?>, ctx: EvalContext): Any? { val r = ctx.env.plFrame().values[slot] as? PlRecord ?: return null; val i = r.columns.indexOfFirst { it.first == field }; return if (i < 0) null else r.values[i] }
}

internal object PlConditions {
    /** PL/pgSQL condition names and the SQLSTATE they stand for (the commonly used ones). */
    private val names = mapOf(
        "unique_violation" to "23505", "foreign_key_violation" to "23503", "not_null_violation" to "23502", "check_violation" to "23514", "restrict_violation" to "23001", "exclusion_violation" to "23P01",
        "integrity_constraint_violation" to "23000", "division_by_zero" to "22012", "numeric_value_out_of_range" to "22003", "invalid_text_representation" to "22P02", "string_data_right_truncation" to "22001",
        "invalid_datetime_format" to "22007", "datetime_field_overflow" to "22008", "data_exception" to "22000", "invalid_parameter_value" to "22023", "null_value_not_allowed" to "22004", "invalid_escape_sequence" to "22025",
        "undefined_table" to "42P01", "undefined_column" to "42703", "undefined_function" to "42883", "undefined_object" to "42704", "duplicate_table" to "42P07", "duplicate_column" to "42701", "duplicate_object" to "42710",
        "duplicate_function" to "42723", "syntax_error" to "42601", "datatype_mismatch" to "42804", "ambiguous_column" to "42702", "invalid_column_reference" to "42P10", "insufficient_privilege" to "42501",
        "raise_exception" to "P0001", "no_data_found" to "P0002", "too_many_rows" to "P0003", "assert_failure" to "P0004", "lock_not_available" to "55P03", "object_not_in_prerequisite_state" to "55000",
        "deadlock_detected" to "40P01", "serialization_failure" to "40001", "transaction_rollback" to "40000", "query_canceled" to "57014", "feature_not_supported" to "0A000", "in_failed_sql_transaction" to "25P02",
        "read_only_sql_transaction" to "25006", "invalid_transaction_state" to "25000", "dependent_objects_still_exist" to "2BP01", "invalid_cursor_name" to "34000", "program_limit_exceeded" to "54000",
        "sql_statement_not_yet_complete" to "03000", "connection_exception" to "08000", "invalid_cursor_state" to "24000", "plpgsql_error" to "P0000", "warning" to "01000", "successful_completion" to "00000",
        "invalid_schema_name" to "3F000", "invalid_name" to "42602", "invalid_foreign_key" to "42830", "invalid_object_definition" to "42P17", "invalid_table_definition" to "42P16", "wrong_object_type" to "42809")

    fun sqlStateOf(condition: String): String? = if (condition.length == 5 && condition.all { it.isLetterOrDigit() } && condition == condition.uppercase() && condition.any { it.isDigit() }) condition else names[condition.lowercase()]

    /** Does a handler for [condition] catch an error with [sqlState]? A condition that ends in 000 names a whole class; OTHERS catches everything except query cancellation and assertion failures. */
    fun matches(condition: String, sqlState: String): Boolean {
        if (condition.equals("others", true)) return sqlState != "57014" && sqlState != "P0004"
        val code = sqlStateOf(condition) ?: return false
        return code == sqlState || (code.endsWith("000") && sqlState.startsWith(code.substring(0, 2)))
    }

    /** The condition name Postgres reports for a SQLSTATE (for `RAISE` without a message), or the SQLSTATE itself. */
    fun nameOf(sqlState: String): String = names.entries.firstOrNull { it.value == sqlState }?.key ?: sqlState
}

/** A trigger on a table: when it fires and the function it calls. */
internal class TriggerDef(val name: String, val table: Relation, val timing: String, val events: Set<String>, val updateColumns: Set<Int>?, val forEachRow: Boolean, val whenBound: Bound?, val function: UserFunction, val args: List<String>,
                 /** CREATE CONSTRAINT TRIGGER: may be deferred to the end of the transaction. */ val constraint: Boolean = false, val deferrable: Boolean = false, val initiallyDeferred: Boolean = false, val fromTable: Table? = null,
                 /** The WHEN condition as the server prints it (information_schema.triggers). */ val whenText: String? = null, /** The WHEN condition as written, for `pg_get_triggerdef`. */ val whenExpr: com.sunbeamforce.lethe.sql.Expr? = null) {
    /** Identity of the pg_constraint row of a constraint trigger (its oid must be stable and differ from the trigger's). */
    val constraintKey = Any()
    @Volatile var enabled = true
}

/** The trigger a PL/pgSQL frame is running for (what the TG_* variables report). */
internal class TriggerInfo(val def: TriggerDef, val op: String) {
    fun valueOf(name: String): Any? = when (name) {
        "tg_name" -> def.name; "tg_when" -> if (def.timing == "INSTEAD") "INSTEAD OF" else def.timing; "tg_level" -> if (def.forEachRow) "ROW" else "STATEMENT"; "tg_op" -> op
        "tg_relid" -> 0L; "tg_relname", "tg_table_name" -> def.table.name; "tg_table_schema" -> def.table.schema; "tg_nargs" -> def.args.size; "tg_argv" -> def.args
        else -> null
    }
    companion object { val names = setOf("tg_name", "tg_when", "tg_level", "tg_op", "tg_relid", "tg_relname", "tg_table_name", "tg_table_schema", "tg_nargs", "tg_argv") }
}

/** The notice (or warning) a RAISE below ERROR level sends to the client. */
internal class PgNotice(val severity: String, val sqlState: String, val message: String, val detail: String? = null, val hint: String? = null)

/** The scopes the analyzer consults while the PL/pgSQL interpreter prepares one of its statements, and the session whose statement is being analyzed (for user-defined functions). */
internal object PlScopes {
    val current = ThreadLocal<PlScope?>()
    val session = ThreadLocal<EngineSession?>()
}
