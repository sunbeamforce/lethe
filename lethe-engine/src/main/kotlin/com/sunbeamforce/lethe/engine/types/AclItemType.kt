// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

/** `aclitem`: one entry of an access control list, `grantee=privileges/grantor`; the value is its canonical text (see [com.sunbeamforce.lethe.engine.Acls]). */
internal object AclItem : PgType(1033, "aclitem", 12) {
    override fun parse(input: String, session: Session): Any {
        val es = com.sunbeamforce.lethe.engine.PlScopes.session.get()
        val e = com.sunbeamforce.lethe.engine.Acls.parse(input, es?.currentUserName() ?: "postgres")
        if (es != null) for (r in listOf(e.grantee, e.grantor)) if (r.isNotEmpty() && !es.extras.isRole(r)) throw PgException(SqlState.UNDEFINED_OBJECT, "role \"$r\" does not exist")
        return e.toString()
    }
    override fun format(value: Any, session: Session) = value as String
    override fun encode(value: Any): ByteArray = (value as String).toByteArray(Charsets.UTF_8)
    override fun decode(bytes: ByteArray): Any = String(bytes, Charsets.UTF_8)
}
