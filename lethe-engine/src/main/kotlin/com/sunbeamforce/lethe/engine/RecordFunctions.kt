// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import com.sunbeamforce.lethe.sql.FunctionRef
import com.sunbeamforce.lethe.sql.Json

/** Table functions whose columns the query names with a column definition list: `json_to_record`, `json_to_recordset` and their jsonb forms. */
internal object RecordFunctions {
    private val jsonNames = setOf("json_to_record", "jsonb_to_record", "json_to_recordset", "jsonb_to_recordset")

    fun handles(name: String) = name in jsonNames

    /** The plan of [f] when it is one of these functions, or null. */
    fun plan(s: EngineSession, f: FunctionRef, a: Analyzer, argScope: Scope): Queries.FromPlan? {
        val name = f.call.name.name
        if (name !in jsonNames) return null
        if (f.columnDefs.isEmpty()) throw PgException(SqlState.SYNTAX_ERROR, "a column definition list is required for functions returning \"record\"")
        if (f.call.args.size != 1) throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name does not exist")
        val names = f.columnDefs.map { it.first }
        names.firstOrNull { n -> names.count { it == n } > 1 }?.let { throw PgException(SqlState.DUPLICATE_COLUMN, "column name \"$it\" specified more than once") }
        val types = f.columnDefs.map { (_, t) -> TypeSupport.unwrap(TypeSupport.resolve(t)) }
        val jsonb = name.startsWith("jsonb")
        val arg0 = a.bind(f.call.args[0], argScope)
        val arg = if (arg0.type === UnknownType) a.coerce(arg0, if (jsonb) Jsonb else JsonType) else arg0
        if (arg.type !== Jsonb && arg.type !== JsonType) throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${TypeSupport.display(arg.type)}) does not exist")
        val q = f.alias ?: name
        val cols = names.mapIndexed { i, n -> ScopeColumn(q, f.columnAliases.getOrNull(i) ?: n, types[i], i) }
        val set = name.endsWith("recordset")
        return Queries.FromPlan(Scope(cols)) { ctx, _ ->
            val v = arg.eval(emptyArray(), ctx) ?: return@FromPlan if (set) emptyList<Array<Any?>>() else listOf(arrayOfNulls<Any?>(names.size))          // a null document gives no rows, a null record one row of nulls
            val j = JsonOps.parse(v)
            fun row(o: Json.Obj): Array<Any?> = Array(names.size) { i -> o.fields[names[i]]?.let { value(it, types[i], ctx.env.session) } }
            if (set) {
                if (j !is Json.Arr) throw PgException("22023", "cannot call $name on a non-array")
                j.elements.map { e -> if (e !is Json.Obj) throw PgException("22023", "argument of $name must be an array of objects"); row(e) }
            } else {
                if (j !is Json.Obj) throw PgException("22023", "cannot call $name on a non-object")
                listOf(row(j))
            }
        }
    }

    /** The JSON value [j] as a value of [type]: the way PostgreSQL reads a json field into a column. */
    private fun value(j: Json, type: PgType, session: Session): Any? {
        if (j == Json.Null) return null
        if (type === Jsonb) return JsonbValue(Jsonb.normalize(j))
        if (type === JsonType) return JsonOps.compactText(j)
        if (type is ArrayType && j is Json.Arr) return j.elements.map { value(it, type.element, session) }
        val text = when (j) { is Json.Str -> j.value; is Json.Num -> j.text; is Json.Bool -> if (j.value) "true" else "false"; else -> Jsonb.normalize(j) }
        return BCast.convert(text, Text, type, true, session)
    }
}
