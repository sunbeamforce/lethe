// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import com.sunbeamforce.lethe.sql.QName
import com.sunbeamforce.lethe.sql.Statement as S

/** An operator made with `CREATE OPERATOR`: a name and argument types that run [function]. [left] or [right] is null for a prefix operator. */
internal class UserOperator(var schema: String, val name: String, var owner: String, val left: PgType?, val right: PgType?, val function: UserFunction,
    val commutator: String?, val negator: String?, val hashes: Boolean, val merges: Boolean, val restrict: String?, val join: String?)

/** `CREATE OPERATOR`, `ALTER OPERATOR` and `DROP OPERATOR`, and finding the operator an expression means. */
internal class UserOperators(private val s: EngineSession) {
    private val db get() = s.db

    private fun typeOf(name: String): PgType = TypeSupport.unwrap(s.resolveTypeName(name) ?: throw PgException(SqlState.UNDEFINED_OBJECT, "type \"$name\" does not exist"))

    fun create(st: S.CreateOperator): Result {
        val schema = s.createSchemaOf(st.name)
        val o = st.options
        val check = Regex("[+\\-*/<>=~!@#%^&|`?]+")
        val op = st.name.name
        if (!check.matches(op)) throw PgException("42602", "\"$op\" is not a valid operator name")
        if (op.contains("--") || op.contains("/*")) throw PgException("42602", "\"$op\" is not a valid operator name")
        if (op.length > 1 && (op.endsWith("+") || op.endsWith("-")) && op.none { it in "~!@#%^&|`?" }) throw PgException("42602", "\"$op\" is not a valid operator name")
        val function = o["function"] ?: o["procedure"]
        val left = o["leftarg"]?.let(::typeOf); val right = o["rightarg"]?.let(::typeOf)
        if (left == null && right == null) throw PgException("42P13", "operator argument types must be specified")
        if (left != null && right == null) throw PgException("42P13", "operator right argument type must be specified")
        if (function == null) throw PgException("42P13", "operator function must be specified")
        val argTypes = listOfNotNull(left, right)
        val fname = function.split('.')
        val fschema = if (fname.size == 2) s.schemaFor(fname[0]) else null
        val cands = (if (fschema != null) db.functionsNamed(fschema, fname.last()) else s.relationPath().flatMap { db.functionsNamed(it, fname.last()) })
        val fn = cands.firstOrNull { f -> f.inputParams.map { it.type.oid } == argTypes.map { it.oid } }
            ?: throw PgException(SqlState.UNDEFINED_FUNCTION, "function ${function}(${argTypes.joinToString(", ") { TypeSupport.display(it) }}) does not exist")
        if (db.allOperators().any { it.schema == schema && it.name == op && it.left?.oid == left?.oid && it.right?.oid == right?.oid })
            throw PgException("42723", "operator $op already exists")
        val u = UserOperator(schema, op, s.currentUserName(), left, right, fn, o["commutator"], o["negator"], o["hashes"] == "true", o["merges"] == "true", o["restrict"], o["join"])
        db.addOperator(u); s.undo += { db.removeOperator(u) }
        return Result.Command("CREATE OPERATOR")
    }

    internal fun find(ref: S.OperatorRef): UserOperator? {
        val left = ref.left?.let { TypeSupport.unwrap(TypeSupport.resolve(it)) }; val right = ref.right?.let { TypeSupport.unwrap(TypeSupport.resolve(it)) }
        val schemas = if (ref.name.schema != null) listOf(s.schemaFor(ref.name.schema!!)) else s.relationPath()
        return db.allOperators().firstOrNull { it.name == ref.name.name && it.schema in schemas && it.left?.oid == left?.oid && it.right?.oid == right?.oid }
    }

    private fun describe(ref: S.OperatorRef): String =
        "${ref.name.name}"

    fun drop(st: S.DropOperator): Result {
        for (ref in st.targets) {
            if (ref.left != null && ref.right == null) throw PgException(SqlState.SYNTAX_ERROR, "postfix operators are not supported")
            if (ref.left == null && ref.right == null) throw PgException("42P13", "operator argument types must be specified")
            val u = find(ref)
            if (u == null) {
                if (st.ifExists) continue
                val l = ref.left?.let { TypeSupport.display(TypeSupport.resolve(it)) } ?: "NONE"; val r = ref.right?.let { TypeSupport.display(TypeSupport.resolve(it)) } ?: "NONE"
                throw PgException(SqlState.UNDEFINED_FUNCTION, "operator does not exist: $l ${ref.name.name} $r".replace("NONE ${ref.name.name} ", "${ref.name.name} ").replace(" ${ref.name.name} NONE", " ${ref.name.name}"))
            }
            val readers = readers(u)
            val sig = "${u.name}(${listOfNotNull(u.left, u.right).joinToString(",") { TypeSupport.display(it) }})"
            if (readers.isNotEmpty() && !st.cascade) throw PgException("2BP01", "cannot drop operator $sig because other objects depend on it")
                .withDetail(readers.joinToString("\n") { "${it.second} depends on operator $sig" }).also { it.hint = "Use DROP ... CASCADE to drop the dependent objects too." }
            for ((o, _) in readers) when (o) { is View -> { db.dropView(o); s.undo += { db.addView(o) } } }
            db.removeOperator(u); s.undo += { db.addOperator(u) }
        }
        return Result.Command("DROP OPERATOR")
    }

    /** The views whose definition uses [u]'s name as an operator (read off the parsed query), with how PostgreSQL names them in its DETAIL. */
    private fun readers(u: UserOperator): List<Pair<Any, String>> {
        val needle = Regex("op=(\u0001[^\u0001]*\u0001)?" + java.util.regex.Pattern.quote(u.name) + ",")
        return db.allViews().filter { needle.containsMatchIn(it.query.toString()) }.map { it to "view ${it.name}" }
    }

    fun alter(st: S.AlterOperator): Result {
        val u = find(st.target) ?: throw PgException(SqlState.UNDEFINED_FUNCTION, "operator does not exist: ${st.target.name.name}")
        if (st.action == "OWNER") {
            if (!(st.argument == s.userName || st.argument == "postgres" || db.roles.contains(st.argument))) throw PgException(SqlState.UNDEFINED_OBJECT, "role \"${st.argument}\" does not exist")
            val old = u.owner; u.owner = st.argument; s.undo += { u.owner = old }
        } else {
            val new = s.schemaFor(st.argument)
            if (db.allOperators().any { it !== u && it.schema == new && it.name == u.name && it.left?.oid == u.left?.oid && it.right?.oid == u.right?.oid }) throw PgException("42723", "operator ${u.name} already exists in schema \"$new\"")
            val old = u.schema; u.schema = new; s.undo += { u.schema = old }
        }
        return Result.Command("ALTER OPERATOR")
    }

    /** The user operators named [name] that [schema] (or the search path, when null) lets a statement see. */
    private fun candidates(name: String, schema: String?, arity: Int): List<UserOperator> {
        val all = db.allOperators(); if (all.isEmpty()) return emptyList()
        val schemas = if (schema != null) listOf(s.schemaFor(schema)) else s.relationPath()
        return all.filter { it.name == name && it.schema in schemas && (if (arity == 2) it.left != null else it.left == null) }
    }

    /** The call of the user operator `l op r` (or `op r` with [l] null) means, or null when there is none that fits. */
    fun bind(a: Analyzer, written: String, l: Bound?, r: Bound): Bound? {
        val (schema, op) = if (written.startsWith("\u0001")) written.substring(1).split("\u0001").let { it[0] to it[1] } else null to written
        val cands = candidates(op, schema, if (l == null) 1 else 2).ifEmpty { return null }
        val args = if (l == null) listOf(r) else listOf(l, r)
        val (fn, bound) = UserFunctions.resolve(a, cands.map { it.function }, args) ?: return null
        return UserFunctions.call(fn, bound)
    }
}
