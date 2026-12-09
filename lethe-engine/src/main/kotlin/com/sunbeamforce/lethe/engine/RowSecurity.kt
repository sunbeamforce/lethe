// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.PgException
import com.sunbeamforce.lethe.sql.Expr

/**
 * Row level security as the server applies it: which policies count for the role, how they combine (permissive ones OR-ed, restrictive ones AND-ed, no permissive one means no rows)
 * and who is exempt (superusers, BYPASSRLS roles, owners unless the table is FORCEd).
 */
internal class RowSecurity(private val s: EngineSession) {
    private val db get() = s.db

    /** Is [t] filtered for the role whose rights count now? With `row_security = off` a role that would be filtered gets an error instead. */
    fun applies(t: Table): Boolean {
        if (!t.rowSecurity || s.enforce.off) return false
        val role = s.enforce.role()
        if (db.isSuper(role) || db.roleAttrs[role]?.bypassRls == true) return false
        val owner = t.owner.ifEmpty { "postgres" }
        if (!t.forceRowSecurity && (owner == role || owner in db.inheritedRoles(role))) return false
        if (s.settings["row_security"].equals("off", true)) throw PgException("42501", "query would be affected by row-level security policy for table \"${t.name}\"").also { if (t.forceRowSecurity && (owner == role || owner in db.inheritedRoles(role))) it.hint = "To disable the policy for the table's owner, use ALTER TABLE NO FORCE ROW LEVEL SECURITY." }
        return true
    }

    private fun applicable(t: Table, cmd: String): List<Policy> {
        val role = s.enforce.role(); val who = db.inheritedRoles(role)
        return t.policies.filter { p -> (p.command == "ALL" || p.command == cmd) && p.roles.any { it == "\$public" || it == "public" || it in who } }
    }

    /** The condition a row must meet for [cmd] (`SELECT`, `INSERT`, `UPDATE`, `DELETE`): the USING parts, or with [check] the WITH CHECK parts (USING when a policy has no check). Null when [t] is not filtered. */
    fun expr(t: Table, cmd: String, check: Boolean): Expr? {
        if (!applies(t)) return null
        val ps = applicable(t, cmd)
        fun part(p: Policy): Expr? = if (check) (p.check ?: p.using) else p.using
        val permissive = ps.filter { it.permissive }.mapNotNull(::part)
        val restrictive = ps.filter { !it.permissive }.mapNotNull(::part)
        val base: Expr = when { permissive.isEmpty() -> Expr.Const(Expr.Const.Kind.BOOLEAN, "false"); permissive.size == 1 -> permissive[0]; else -> Expr.Or(permissive) }
        return if (restrictive.isEmpty()) base else Expr.And(listOf(base) + restrictive)
    }

    /** The tables whose policies are being bound right now: a policy that reads its own table (directly or through another table's policy) can never finish. */
    private val expanding = ThreadLocal.withInitial { ArrayList<Table>() }

    fun bound(t: Table, cmd: String, check: Boolean, a: Analyzer, scope: Scope): Bound? {
        val e = expr(t, cmd, check) ?: return null
        val stack = expanding.get()
        if (stack.any { it === t }) throw PgException("42P17", "infinite recursion detected in policy for relation \"${t.name}\"")
        stack.add(t)
        try { return a.boolean(a.bind(e, scope)) } finally { stack.removeAt(stack.size - 1) }
    }

    fun violation(t: Table, usingExpression: Boolean = false) =
        PgException("42501", "new row violates row-level security policy${if (usingExpression) " (USING expression)" else ""} for table \"${t.name}\"")

    /** MERGE does not skip a matched target row the UPDATE or DELETE policy hides; it refuses. */
    fun targetViolation(t: Table) = PgException("42501", "target row violates row-level security policy (USING expression) for table \"${t.name}\"")
}
