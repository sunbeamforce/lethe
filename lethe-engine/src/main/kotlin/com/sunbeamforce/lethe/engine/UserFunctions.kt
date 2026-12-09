// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*

/** Finding the user-defined function a call means, and binding it into an expression. */
internal object UserFunctions {
    private class Match(val fn: UserFunction, val bound: List<Bound>, val score: Int)

    /**
     * The function (of [candidates]) that fits [args] best, with the arguments converted to its parameter types and missing trailing ones filled from their defaults; null if none fits.
     * A polymorphic function is matched through the real types of the arguments and comes back as its instance for them; a variadic parameter collects the trailing arguments into an
     * array (unless the call said `VARIADIC`, which passes the array itself).
     */
    fun resolve(a: Analyzer, candidates: List<UserFunction>, args: List<Bound>, variadicCall: Boolean = false): Pair<UserFunction, List<Bound>>? {
        var best: Match? = null; var pending: PgException? = null
        for (fn in candidates) {
            val m = try { match(a, fn, args, variadicCall) } catch (e: PgException) { if (pending == null) pending = e; null } ?: continue
            if (best == null || m.score > best.score) best = m
        }
        if (best == null) { pending?.let { throw it }; return null }
        return best.fn to best.bound
    }

    private fun unify(known: PgType?, t: PgType): PgType? = if (known == null) t else if (known === t || known.oid == t.oid && known !is ArrayType) known else if (known is ArrayType && t is ArrayType && unify(known.element, t.element) != null) known else null

    private fun match(a: Analyzer, fn: UserFunction, args: List<Bound>, variadicCall: Boolean): Match? {
        val ins = fn.inputParams
        val variadicIdx = ins.indexOfFirst { it.mode == "VARIADIC" }
        val packed = variadicIdx >= 0 && !variadicCall && args.size > variadicIdx          // with no trailing argument the parameter needs its default
        val pairs: List<Pair<PgType, Bound>>
        if (packed) {
            val vt = ins[variadicIdx].type
            val elementType: PgType = (vt as? ArrayType)?.element ?: when (vt) { PseudoTypes.AnyArray -> PseudoTypes.AnyElement; PseudoTypes.AnyCompatibleArray -> PseudoTypes.AnyCompatible; else -> return null }
            pairs = args.mapIndexed { i, arg -> (if (i < variadicIdx) ins[i].type else elementType) to arg }
        } else {
            if (args.size > ins.size || ins.drop(args.size).any { it.default == null }) return null
            pairs = args.mapIndexed { i, arg -> ins[i].type to arg }
        }
        // the real types behind anyelement and anycompatible
        var elem: PgType? = null; val compat = ArrayList<PgType>(); var unknownPoly = false
        for ((pt, arg) in pairs) {
            if (pt !is PseudoType) continue
            val at = arg.type
            if (at === UnknownType) { unknownPoly = true; continue }
            if (pt.isArray) {
                val el = (at as? ArrayType)?.element ?: return null
                if (pt.compatible) compat += el else elem = unify(elem, el) ?: return null
            } else {
                if (pt === PseudoTypes.AnyNonArray || pt === PseudoTypes.AnyCompatibleNonArray) if (at is ArrayType) return null
                if (pt.compatible) compat += at else elem = unify(elem, at) ?: return null
            }
        }
        val allTypes = fn.params.map { it.type } + listOfNotNull(fn.returnType) + fn.columns.map { it.second }
        val needsElem = allTypes.any { it is PseudoType && !it.compatible }; val needsCompat = allTypes.any { it is PseudoType && it.compatible }
        if (needsElem && elem == null) { if (unknownPoly) throw PgException(SqlState.DATATYPE_MISMATCH, "could not determine polymorphic type because input has type unknown"); return null }
        var common: PgType? = null
        if (needsCompat) {
            for (t in compat) common = if (common == null) t else TypeSupport.commonType(common, t) ?: return null
            if (common == null) { if (unknownPoly) throw PgException(SqlState.DATATYPE_MISMATCH, "could not determine polymorphic type because input has type unknown"); return null }
        }
        val target = if (fn.polymorphic) fn.instantiate(elem, common) else fn
        val tIns = target.inputParams
        val elementTarget: PgType? = if (packed) (tIns[variadicIdx].type as ArrayType).element else null
        var score = 0
        for ((i, arg) in args.withIndex()) {
            val pt = if (packed && i >= variadicIdx) elementTarget!! else tIns[i].type
            when {
                arg.type === pt || arg.type.oid == pt.oid -> score += 4
                arg.type === UnknownType -> score += if (TypeSupport.isTextLike(pt)) 2 else 1
                TypeSupport.implicitlyCastable(arg.type, pt) -> score += 3
                else -> return null
            }
        }
        val bound = ArrayList<Bound>()
        if (packed) {
            for (i in 0 until variadicIdx) bound += a.coerce(args[i], tIns[i].type)
            val rest = args.drop(variadicIdx).map { a.coerce(it, elementTarget!!) }
            bound += BCall(ArrayType(elementTarget!!), rest, false, "array") { v, _ -> v.toList() }
        } else {
            for ((i, p) in tIns.withIndex()) {
                if (i < args.size) bound += a.coerce(args[i], p.type)
                else bound += a.coerce(a.bind(p.default!!, Scope.EMPTY), p.type)
            }
        }
        return Match(target, bound, score)
    }

    /** A call in an expression: scalar functions only (set-returning ones go in FROM). */
    fun call(fn: UserFunction, args: List<Bound>): Bound {
        val type = when (fn.returnKind) {
            ReturnKind.SCALAR -> fn.returnType!!
            ReturnKind.VOID -> Void
            ReturnKind.TRIGGER -> throw PgException("0A000", "trigger functions can only be called as triggers")
            else -> throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "set-returning function ${fn.name} in an expression is not supported yet; use it in FROM")
        }
        return BCall(type, args, fn.strict, fn.name) { v, c -> c.env.callFunction(fn, v.toList()) }
    }
}
