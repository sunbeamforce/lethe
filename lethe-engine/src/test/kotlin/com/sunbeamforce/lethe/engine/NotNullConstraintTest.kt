// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** From PostgreSQL 18 every NOT NULL is a named constraint (a row of pg_constraint); the expected rows are what a real 18.7 server returned. */
class NotNullConstraintTest {
    private fun names(s: EngineSession, sql: String): List<String> = (s.execute(sql).single() as Result.Rows).rows.map { it[0] as String }
    private fun s18() = Engine(version = PostgresVersion.V18).connect()
    private fun conNames(s: EngineSession, table: String) = names(s, "select conname from pg_constraint where conrelid = '$table'::regclass order by conname")

    @Test fun everyNotNullColumnHasAConstraintFrom18() {
        val s = s18()
        s.execute("create table t (id int primary key, a int not null, b int constraint b_nn not null, c int)")
        assertEquals(listOf("b_nn", "t_a_not_null", "t_id_not_null", "t_pkey"), conNames(s, "t"))
        s.execute("alter table t alter column c set not null")
        assertEquals("t_c_not_null", names(s, "select conname from pg_constraint where conrelid = 't'::regclass and conkey = array[4]::int2[]").single())
        s.execute("alter table t alter column c drop not null")
        s.execute("alter table t add constraint c_must not null c")
        assertEquals(listOf("b_nn", "c_must", "t_a_not_null", "t_id_not_null", "t_pkey"), conNames(s, "t"))
        s.execute("alter table t drop constraint c_must")
        assertEquals(listOf("b_nn", "t_a_not_null", "t_id_not_null", "t_pkey"), conNames(s, "t"))
        assertEquals("false", (s.execute("select attnotnull from pg_attribute where attrelid = 't'::regclass and attname = 'c'").single() as Result.Rows).rows[0][0].toString())
    }

    @Test fun namesSurviveRenamesAndNewOnesUseTheNewTableName() {
        val s = s18()
        s.execute("create table t (id int primary key, a int not null, c int)")
        s.execute("alter table t rename column a to a2")
        s.execute("alter table t rename to t2")
        s.execute("alter table t2 alter column c set not null")
        s.execute("alter table t2 add column d int not null default 0")
        assertEquals(listOf("t2_c_not_null", "t2_d_not_null", "t_a_not_null", "t_id_not_null", "t_pkey"), conNames(s, "t2"))          // the key's index keeps its name too
        s.execute("alter table t2 drop column a2")
        assertEquals(listOf("t2_c_not_null", "t2_d_not_null", "t_id_not_null", "t_pkey"), conNames(s, "t2"))
    }

    @Test fun informationSchemaListsThemAsChecks() {
        val s = s18()
        s.execute("create table tt (id int primary key, v int not null)")
        assertEquals(listOf("tt_id_not_null", "tt_v_not_null"), names(s, "select constraint_name from information_schema.check_constraints where constraint_name like 'tt%' order by 1"))
        assertEquals(listOf("id IS NOT NULL", "v IS NOT NULL"), names(s, "select check_clause from information_schema.check_constraints where constraint_name like 'tt%' order by 1"))
        assertEquals("NOT NULL id", names(s, "select pg_get_constraintdef(oid) from pg_constraint where conname = 'tt_id_not_null'").single())
    }

    @Test fun aPartitionTakesItsParentsConstraintName() {
        val s = s18()
        s.execute("create table p (a int not null, b int) partition by list (a)")
        s.execute("create table c partition of p for values in (1)")
        assertEquals(listOf("p_a_not_null"), conNames(s, "c"))
        assertEquals(listOf("false"), names(s, "select conislocal::text from pg_constraint where conrelid = 'c'::regclass"))
    }

    @Test fun earlierProfilesHaveNoSuchRows() {
        val s = Engine(version = PostgresVersion.V17).connect()
        s.execute("create table t (id int primary key, a int not null)")
        assertEquals(listOf("t_pkey"), conNames(s, "t"))
    }
}
