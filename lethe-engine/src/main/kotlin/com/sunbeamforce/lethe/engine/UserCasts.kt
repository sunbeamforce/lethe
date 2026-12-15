// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import com.sunbeamforce.lethe.sql.Statement as S

/** A cast made with `CREATE CAST`. [method] is `f` (a function), `i` (through the text forms of the types) or `b` (binary coercible); [context] is `e` (only an explicit cast), `a` (also in assignments) or `i` (also implicit). */
internal class UserCast(val source: PgType, val target: PgType, val function: UserFunction?, val method: Char, val context: Char)

/** `CREATE CAST` and `DROP CAST`, and the call an explicit or implicit conversion makes when a user cast covers the pair of types. */
internal class UserCasts(private val s: EngineSession) {
    private val db get() = s.db

    private fun typeOf(r: com.sunbeamforce.lethe.sql.TypeRef): PgType = TypeSupport.unwrap(TypeSupport.resolve(r))

    /** Whether a value of [a] is stored the same as one of [b] (the types are the same, or both are text types). */
    private fun binaryCoercible(a: PgType, b: PgType): Boolean = a.oid == b.oid || (TypeSupport.isTextLike(a) && TypeSupport.isTextLike(b)) || (a is DomainType && binaryCoercible(a.base, b))

    fun create(st: S.CreateCast): Result {
        val source = typeOf(st.source); val target = typeOf(st.target)
        var fn: UserFunction? = null
        if (st.method == 'f') {
            val name = st.function!!; val argTypes = st.functionArgs!!.map(::typeOf)
            val schemas = if (name.schema != null) listOf(s.schemaFor(name.schema!!)) else s.relationPath()
            fn = schemas.flatMap { db.functionsNamed(it, name.name) }.firstOrNull { f -> f.inputParams.map { it.type.oid } == argTypes.map { it.oid } }
                ?: throw PgException(SqlState.UNDEFINED_FUNCTION, "function ${name.name}(${argTypes.joinToString(", ") { TypeSupport.display(it) }}) does not exist")
            val n = fn.inputParams.size
            if (n < 1 || n > 3) throw PgException("42P17", "cast function must take one to three arguments")
            if (!binaryCoercible(source, fn.inputParams[0].type)) throw PgException("42P17", "argument of cast function must match or be binary-coercible from source data type")
            if (n >= 2 && fn.inputParams[1].type.oid != Int4.oid) throw PgException("42P17", "second argument of cast function must be type integer")
            if (n == 3 && fn.inputParams[2].type.oid != Bool.oid) throw PgException("42P17", "third argument of cast function must be type boolean")
            if (fn.returnType == null || !binaryCoercible(fn.returnType, target)) throw PgException("42P17", "return data type of cast function must match or be binary-coercible to target data type")
        } else if (st.method == 'b') {
            if (!binaryCoercible(source, target)) throw PgException("42P17", "source and target data types are not physically compatible")
        }
        if (db.allCasts().any { it.source.oid == source.oid && it.target.oid == target.oid })
            throw PgException("42710", "cast from type ${TypeSupport.display(source)} to type ${TypeSupport.display(target)} already exists")
        val c = UserCast(source, target, fn, st.method, st.context)
        db.addCast(c); s.undo += { db.removeCast(c) }
        return Result.Command("CREATE CAST")
    }

    fun drop(st: S.DropCast): Result {
        val source = try { typeOf(st.source) } catch (e: PgException) { if (st.ifExists && e.sqlState == SqlState.UNDEFINED_OBJECT) return Result.Command("DROP CAST") else throw e }
        val target = try { typeOf(st.target) } catch (e: PgException) { if (st.ifExists && e.sqlState == SqlState.UNDEFINED_OBJECT) return Result.Command("DROP CAST") else throw e }
        val c = db.allCasts().firstOrNull { it.source.oid == source.oid && it.target.oid == target.oid }
        if (c == null) {
            if (st.ifExists) return Result.Command("DROP CAST")
            throw PgException(SqlState.UNDEFINED_OBJECT, "cast from type ${TypeSupport.display(source)} to type ${TypeSupport.display(target)} does not exist")
        }
        db.removeCast(c); s.undo += { db.addCast(c) }
        return Result.Command("DROP CAST")
    }

    /** The user cast from [from] to [to], if any. */
    fun find(from: PgType, to: PgType): UserCast? = if (db.allCasts().isEmpty()) null else db.allCasts().firstOrNull { it.source.oid == from.oid && it.target.oid == to.oid }

    /** The conversion of [b] to [target] by [c]. */
    fun bind(a: Analyzer, c: UserCast, b: Bound, explicit: Boolean): Bound {
        when (c.method) {
            'i' -> return BCall(c.target, listOf(b), true, "cast") { v, ctx -> c.target.parse(c.source.format(v[0]!!, ctx.env.session), ctx.env.session) }
            'b' -> return BCast(b, c.source, c.target)
        }
        val fn = c.function!!
        val args = ArrayList<Bound>(); args += a.coerce(b, fn.inputParams[0].type)
        if (fn.inputParams.size >= 2) args += BConst(-1, Int4)
        if (fn.inputParams.size == 3) args += BConst(explicit, Bool)
        return UserFunctions.call(fn, args)
    }
}
