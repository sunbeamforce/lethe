// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

import com.sunbeamforce.lethe.sql.Expr

/** One CHECK constraint of a domain; the expression reads the value as `VALUE`. [compiled] caches what the engine bound it to. */
internal class DomainCheck(@Volatile var name: String, val expr: Expr) {
    public @Volatile var compiled: Any? = null
}

/**
 * `CREATE DOMAIN name AS base [DEFAULT ...] [NOT NULL] [CHECK (...)]`. Values are base values; the domain adds a NOT NULL, a default and checks that run when a value is stored
 * in a column of the domain or cast to it. On the wire a domain is its base type (as in PostgreSQL), so [oid] is the base type's; [domainOid] is the catalog identity.
 * A domain over another domain keeps the root base type here and the intermediate one in [parent].
 */
internal class DomainType(val domainOid: Int, var schema: String, name: String, val base: PgType, val parent: DomainType?) : PgType(base.oid, name, base.typlen), com.sunbeamforce.lethe.engine.AclHolder {
    public @Volatile var createdBy = 0L
    @Volatile override var owner: String = ""
    @Volatile override var acl: List<com.sunbeamforce.lethe.engine.AclEntry>? = null
    public @Volatile var notNull = false
    public @Volatile var default: Expr? = null
    public val checks = java.util.concurrent.CopyOnWriteArrayList<DomainCheck>()
    public val qualified: String get() = "$schema.$name"

    override fun parse(input: String, session: Session): Any = base.parse(input, session)
    override fun format(value: Any, session: Session) = base.format(value, session)
    override fun encode(value: Any): ByteArray = base.encode(value)
    override fun decode(bytes: ByteArray): Any = base.decode(bytes)

    /** This domain and the ones it is built on, innermost last. */
    public val chain: List<DomainType> get() = generateSequence(this) { it.parent }.toList()
}
