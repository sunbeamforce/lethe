// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.PgException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class PrivilegesTest {
    private fun one(s: EngineSession, sql: String): Any? = (s.execute(sql).single() as Result.Rows).rows.single()[0]
    private fun denied(s: EngineSession, sql: String, message: String) = assertEquals(message, assertThrows(PgException::class.java) { s.execute(sql) }.also { assertEquals("42501", it.sqlState) }.message)

    private fun world(): EngineSession {
        val s = Engine().connect()
        s.execute("create role app"); s.execute("create role boss")
        s.execute("grant create on schema public to boss")
        s.execute("set role boss"); s.execute("create table t (id serial primary key, v text)"); s.execute("reset role")
        s.execute("insert into t (v) values ('a')")
        return s
    }

    @Test fun aRoleWithoutPrivilegesIsRefusedAndGrantsOpenTheDoor() {
        val s = world()
        s.execute("set role app")
        denied(s, "select * from t", "permission denied for table t")
        denied(s, "insert into t (v) values ('x')", "permission denied for table t")
        s.execute("reset role"); s.execute("grant select on t to app"); s.execute("set role app")
        assertEquals(1L, one(s, "select count(*) from t"))
        denied(s, "update t set v = 'z'", "permission denied for table t")
        denied(s, "alter table t add column z int", "must be owner of table t")
        s.execute("reset role"); s.execute("revoke select on t from app"); s.execute("set role app")
        denied(s, "select * from t", "permission denied for table t")
    }

    @Test fun aPreparedStatementIsCheckedAgainForTheRoleThatRunsIt() {
        val s = world()
        val p = s.prepare("select count(*) from t")
        assertEquals(1L, ((s.execute(p, emptyList()) as Result.Rows).rows.single()[0]))
        s.execute("set role app")
        assertEquals("42501", assertThrows(PgException::class.java) { s.execute(p, emptyList()) }.sqlState)
    }

    @Test fun theSwitchOffRestoresSuperuserBehaviour() {
        val s = world()
        s.execute("set role app")
        s.enforce.off = true
        assertEquals(1L, one(s, "select count(*) from t"))
        s.enforce.off = false
        denied(s, "select * from t", "permission denied for table t")
    }

    @Test fun securityDefinerFunctionsRunAsTheirOwnerAndViewsReadAsTheirOwner() {
        val s = world()
        s.execute("set role boss"); s.execute("create function who() returns text language sql security definer as 'select current_user::text'")
        s.execute("create view v as select count(*) as n from t"); s.execute("grant select on v to app"); s.execute("reset role")
        s.execute("grant execute on function who() to app"); s.execute("set role app")
        assertEquals("boss", one(s, "select who()"))
        assertEquals("app", one(s, "select current_user"))
        assertEquals(1L, one(s, "select n from v"))
        denied(s, "select * from t", "permission denied for table t")
    }

    @Test fun roleSwitchingNeedsMembershipAndSequencesNeedUsage() {
        val s = world()
        s.execute("create role login1"); s.userName = "login1"
        assertEquals("42501", assertThrows(PgException::class.java) { s.execute("set role app") }.sqlState)
        s.userName = "boot"; s.execute("grant app to login1"); s.userName = "login1"
        s.execute("set role app"); assertEquals("app", one(s, "select current_user"))
        denied(s, "select nextval('t_id_seq')", "permission denied for sequence t_id_seq")
    }
}
