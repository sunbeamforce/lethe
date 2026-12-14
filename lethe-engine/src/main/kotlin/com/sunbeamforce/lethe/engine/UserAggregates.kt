// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import com.sunbeamforce.lethe.sql.Expr
import com.sunbeamforce.lethe.sql.QName

/** `CREATE AGGREGATE`: checking the definition, and running a user-defined aggregate by binding its transition and final calls as ordinary expressions. */
internal object UserAggregates {
    private fun stateScope(agg: UserAggregate) = Scope(listOf(ScopeColumn(null, "state", agg.stateType, 0)) + agg.argTypes.mapIndexed { i, t -> ScopeColumn(null, "a${i + 1}", t, i + 1) })
    /** The functions behind operators, which `CREATE AGGREGATE` commonly names (`int4pl`, `float8larger`, `textcat`): they exist here as the operators or as `greatest` and `least`. */
    private val operatorFunctions: Map<String, String> = buildMap {
        for (t in listOf("int2", "int4", "int8", "float4", "float8")) { put("${t}pl", "+"); put("${t}mi", "-"); put("${t}mul", "*"); put("${t}larger", "greatest"); put("${t}smaller", "least") }
        put("numeric_add", "+"); put("numeric_sub", "-"); put("numeric_mul", "*"); put("numeric_larger", "greatest"); put("numeric_smaller", "least")
        put("textcat", "||"); put("text_larger", "greatest"); put("text_smaller", "least"); put("interval_pl", "+"); put("date_larger", "greatest"); put("date_smaller", "least")
        put("timestamptz_larger", "greatest"); put("timestamptz_smaller", "least"); put("timestamp_larger", "greatest"); put("timestamp_smaller", "least")
    }
    private fun transitionCall(agg: UserAggregate): Expr {
        val state = Expr.ColumnRef(null, "state")
        val inputs = agg.argTypes.indices.map { Expr.ColumnRef(null, "a${it + 1}") }
        val op = operatorFunctions[agg.sfunc]
        if (op != null && inputs.size == 1) return if (op == "greatest" || op == "least") Expr.Call(QName(null, op), listOf(state, inputs[0])) else Expr.Binary(op, state, inputs[0])
        return Expr.Call(QName(null, agg.sfunc), listOf<Expr>(state) + inputs)
    }
    private fun finalCall(agg: UserAggregate) = agg.finalfunc?.let { Expr.Call(QName(null, it), listOf(Expr.ColumnRef(null, "state"))) }

    /** Binds the transition and final functions as a call would: a function that does not exist, or whose types do not fit, fails here. */
    fun check(s: EngineSession, agg: UserAggregate) {
        val a = Analyzer(s.session)
        val t = a.bind(transitionCall(agg), stateScope(agg))
        if (t.type.oid != agg.stateType.oid && !(t.type === UnknownType)) throw PgException(SqlState.DATATYPE_MISMATCH, "return type of transition function ${agg.sfunc} is not ${TypeSupport.display(agg.stateType)}")
        finalCall(agg)?.let { a.bind(it, Scope(listOf(ScopeColumn(null, "state", agg.stateType, 0)))) }
        agg.initcond?.let { agg.stateType.parse(it, s.session) }          // the initial condition must be a valid value of the state type
    }

    fun resolve(a: Analyzer, name: String, args0: List<Bound>, star: Boolean, distinct: Boolean): AggSpec? {
        val session = PlScopes.session.get() ?: return null
        val candidates = session.relationPath().flatMap { session.db.aggregatesNamed(it, name) }.ifEmpty { return null }
        val args = if (star) emptyList() else args0
        val agg = candidates.firstOrNull { c -> c.argTypes.size == args.size && c.argTypes.indices.all { i -> args[i].type.oid == c.argTypes[i].oid || args[i].type === UnknownType } }
            ?: candidates.firstOrNull { c -> c.argTypes.size == args.size && c.argTypes.indices.all { i -> TypeSupport.implicitlyCastable(args[i].type, c.argTypes[i]) } }
            ?: throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")
        val coerced = args.mapIndexed { i, b -> a.coerce(b, agg.argTypes[i]) }
        val scope = stateScope(agg)
        val tBound = Analyzer(session.session).bind(transitionCall(agg), scope)
        val fBound = finalCall(agg)?.let { Analyzer(session.session).bind(it, Scope(listOf(ScopeColumn(null, "state", agg.stateType, 0)))) }
        val resultType = fBound?.type ?: agg.stateType
        val strictTransition = session.db.functionsNamed(session.schemaOf(QName(null, agg.sfunc)), agg.sfunc).firstOrNull()?.strict ?: true
        val strictFinal = agg.finalfunc?.let { f -> session.db.functionsNamed(session.schemaOf(QName(null, f)), f).firstOrNull()?.strict ?: true } ?: false
        return AggSpec(name, coerced, distinct, resultType) {
            object : Accumulator {
                val env = PlScopes.session.get()!!
                var state: Any? = agg.initcond?.let { agg.stateType.parse(it, env.session) }
                var started = agg.initcond != null          // a strict transition function with no initial condition starts from the first non-null input
                override fun add(args: Array<Any?>) {
                    val row = arrayOfNulls<Any?>(1 + agg.argTypes.size)
                    for (i in agg.argTypes.indices) row[1 + i] = args[i]
                    if (strictTransition) {
                        if (agg.argTypes.indices.any { row[1 + it] == null }) return
                        if (!started) { state = row.getOrNull(1); started = true; return }
                    }
                    if (strictTransition && state == null) return
                    row[0] = state
                    state = tBound.eval(row, EvalContext(emptyArray(), env))
                }
                override fun result(): Any? {
                    if (fBound == null) return state
                    if (strictFinal && state == null) return null
                    return fBound.eval(arrayOf(state), EvalContext(emptyArray(), env))
                }
            }
        }
    }
}
