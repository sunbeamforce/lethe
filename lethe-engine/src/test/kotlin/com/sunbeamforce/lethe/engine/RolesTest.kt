// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.PgException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class RolesTest {
    private fun one(s: EngineSession, sql: String): Any? = (s.execute(sql).single() as Result.Rows).rows.single()[0]

    @Test fun switchingToASuperuserRoleChangesCurrentUser() {
        val s = Engine().connect()
        s.userName = "boot"
        s.execute("create role sup superuser")
        s.execute("set role sup")
        assertEquals("sup", one(s, "select current_user")); assertEquals("boot", one(s, "select session_user"))
        s.execute("reset role")
        assertEquals("boot", one(s, "select current_user"))
        s.execute("begin"); s.execute("set local role sup"); assertEquals("sup", one(s, "select current_user")); s.execute("commit")
        assertEquals("boot", one(s, "select current_user"))
    }

    @Test fun switchingToAPlainRoleChangesCurrentUserAndPoliciesApplyToIt() {
        val s = Engine().connect()
        s.execute("create role plain")
        s.execute("create table t (a int)"); s.execute("insert into t values (1), (2)"); s.execute("alter table t enable row level security")
        s.execute("set role plain"); assertEquals("plain", one(s, "select current_user"))
        assertEquals("42501", assertThrows(PgException::class.java) { s.execute("select * from t") }.sqlState)          // no grant yet
        s.execute("reset role"); s.execute("grant select on t to plain"); s.execute("set role plain")
        assertEquals(0L, one(s, "select count(*) from t"))                      // enabled, no policy: nothing is visible
        s.execute("reset role"); s.execute("create policy p on t for select using (a = 1)"); s.execute("set role plain")
        assertEquals(1L, one(s, "select count(*) from t"))
        s.execute("reset role"); s.execute("create role bypass bypassrls"); s.execute("grant select on t to bypass"); s.execute("set role bypass")
        assertEquals(2L, one(s, "select count(*) from t"))
    }

    @Test fun aConnectionAsARoleNeedsLoginAndAnUnknownNameIsTheBootstrapSuperuser() {
        val engine = Engine()
        val admin = engine.connect(); admin.execute("create role plain"); admin.execute("create role app login")
        val a = engine.connect(); a.userName = "plain"
        assertEquals("28000", a.startupRefusal()!!.sqlState)
        val b = engine.connect(); b.userName = "app"; assertNull(b.startupRefusal())
        val c = engine.connect(); c.userName = "test"; assertNull(c.startupRefusal())
        a.enforce.off = true; assertNull(a.startupRefusal())
    }

    @Test fun dropRoleRules() {
        val s = Engine().connect()
        s.execute("create role sup superuser")
        assertEquals("22023", assertThrows(PgException::class.java) { s.execute("drop role current_user") }.sqlState)
        s.execute("set role sup")
        assertEquals("55006", assertThrows(PgException::class.java) { s.execute("drop role sup") }.sqlState)
        s.execute("reset role"); s.execute("drop role sup")
    }

    @Test fun clonesKeepRolesAndTheirAttributes() {
        val engine = Engine(); val s = engine.connect()
        s.execute("create role sup superuser")
        val clone = Cloning.clone(engine.database, "copy")
        assertEquals(true, clone.roleAttrs["sup"]?.superuser)
    }

    @Test fun objectsRecordTheirCreatingRoleAndClonesKeepOwners() {
        val engine = Engine(); val s = engine.connect()
        s.execute("create role maker superuser")
        s.execute("set role maker")
        s.execute("create table owned (id serial primary key)"); s.execute("create schema s1")
        s.execute("reset role")
        assertEquals("maker", engine.database.table("public", "owned")!!.owner)
        assertEquals("maker", engine.database.sequence("public", "owned_id_seq")!!.owner)
        assertEquals("maker", engine.database.schemaOwner("s1"))
        assertEquals("pg_database_owner", engine.database.schemaOwner("public"))
        s.execute("create role other"); s.execute("alter table owned owner to other")
        assertEquals("other", engine.database.sequence("public", "owned_id_seq")!!.owner)          // an owned sequence follows its table
        val clone = Cloning.clone(engine.database, "copy")
        assertEquals("other", clone.table("public", "owned")!!.owner)
        assertEquals("maker", clone.schemaOwner("s1"))
        assertEquals("2BP01", assertThrows(PgException::class.java) { s.execute("drop role other") }.sqlState)
        s.execute("reassign owned by other to maker"); s.execute("drop role other")
    }

    @Test fun passwordsAreStoredHashedAndCheckedOnRequest() {
        val engine = Engine(); val admin = engine.connect()
        admin.execute("create role app login password 'secret'")
        assertEquals(true, (one(admin, "select rolpassword like 'SCRAM-SHA-256$%' from pg_authid where rolname = 'app'")))
        val a = engine.connect(); a.userName = "app"
        System.setProperty("lethe.auth", "password")
        try {
            assertEquals(true, a.passwordRequired())
            assertNull(a.passwordRefusal("secret"))
            assertEquals("28P01", a.passwordRefusal("wrong")!!.sqlState)
            admin.execute("alter role app valid until '2000-01-01'")
            assertEquals("28P01", a.passwordRefusal("secret")!!.sqlState)          // expired
            admin.execute("alter role app valid until 'infinity' password null")
            assertEquals("28P01", a.passwordRefusal("secret")!!.sqlState)          // no password at all
        } finally { System.clearProperty("lethe.auth") }
        assertEquals(false, a.passwordRequired())
        admin.execute("alter role app set password_encryption = 'md5'")
        admin.execute("set password_encryption = 'md5'"); admin.execute("alter role app password 'x'")
        assertEquals(true, (one(admin, "select rolpassword like 'md5%' from pg_authid where rolname = 'app'")))
    }

    @Test fun connectionLimitCountsTheRolesOtherSessions() {
        val engine = Engine(); val admin = engine.connect()
        admin.execute("create role lim login connection limit 1")
        val first = engine.connect(); first.userName = "lim"; assertNull(first.startupRefusal())
        val second = engine.connect(); second.userName = "lim"
        assertEquals("53300", second.startupRefusal()!!.sqlState)
    }

    @Test fun renamingARoleMovesItsOwnershipAndPrivileges() {
        val s = Engine().connect()
        s.execute("create role a1"); s.execute("create role a2"); s.execute("grant create on schema public to a1")
        s.execute("set role a1"); s.execute("create table t (id int)"); s.execute("reset role")
        s.execute("grant select on t to a2"); s.execute("grant a1 to a2")
        s.execute("alter role a1 rename to b1")
        assertEquals("b1", one(s, "select tableowner from pg_tables where tablename = 't'"))
        assertEquals(if (((System.getProperty("lethe.postgres.version") ?: "16").substringBefore('.').toIntOrNull() ?: 16) >= 17) "{b1=arwdDxtm/b1,a2=r/b1}" else "{b1=arwdDxt/b1,a2=r/b1}", one(s, "select relacl::text from pg_class where relname = 't'"))
        assertEquals("b1", one(s, "select roleid::regrole::text from pg_auth_members where member = 'a2'::regrole"))
    }

    @Test fun predefinedRolesCannotBeChangedAndFunctionSettingsLastForTheCall() {
        val s = Engine().connect()
        assertEquals("42939", assertThrows(PgException::class.java) { s.execute("alter role pg_monitor createdb") }.sqlState)
        assertEquals("2BP01", assertThrows(PgException::class.java) { s.execute("drop role pg_monitor") }.sqlState)
        s.execute("create function f() returns text language sql set work_mem = '7MB' as 'select current_setting(''work_mem'')'")
        assertEquals("7MB", one(s, "select f()")); assertEquals("4MB", one(s, "select current_setting('work_mem')"))
        s.execute("alter function f() reset all"); assertEquals("4MB", one(s, "select f()"))
    }
}
