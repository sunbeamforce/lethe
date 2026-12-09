// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.PgException
import com.sunbeamforce.lethe.engine.types.PgNumeric
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class EngineTest {
    private fun rows(s: EngineSession, sql: String): List<List<Any?>> = (s.execute(sql).single() as Result.Rows).rows.map { it.toList() }

    @Test fun createInsertSelect() {
        val s = Engine().connect()
        s.execute("create table t (id bigserial primary key, name varchar(5) not null default 'x', n numeric(10,2))")
        assertEquals("INSERT 0 2", s.execute("insert into t (name, n) values ('a', 1.005), ('bb', 2)").single().tag)
        assertEquals(listOf(listOf(1L, "a", PgNumeric.Finite(BigDecimal("1.01"))), listOf(2L, "bb", PgNumeric.Finite(BigDecimal("2.00")))), rows(s, "select * from t order by id"))
        assertEquals(listOf(listOf("A")), rows(s, "select upper(name) from t where id = 1"))
        assertEquals(listOf(listOf(3)), rows(s, "select 1 + 2"))
    }

    @Test fun errorsCarrySqlstates() {
        val s = Engine().connect()
        s.execute("create table t (id int primary key, name varchar(3) not null)")
        s.execute("insert into t values (1, 'a')")
        assertEquals("23505", assertThrows(PgException::class.java) { s.execute("insert into t values (1, 'b')") }.sqlState)
        assertEquals("23502", assertThrows(PgException::class.java) { s.execute("insert into t values (2, null)") }.sqlState)
        assertEquals("22001", assertThrows(PgException::class.java) { s.execute("insert into t values (3, 'abcd')") }.sqlState)
        assertEquals("42703", assertThrows(PgException::class.java) { s.execute("select nope from t") }.sqlState)
        assertEquals("42P01", assertThrows(PgException::class.java) { s.execute("select 1 from nope") }.sqlState)
        assertEquals("22012", assertThrows(PgException::class.java) { s.execute("select 1/0") }.sqlState)
        assertEquals("22003", assertThrows(PgException::class.java) { s.execute("select 2147483647 + 1") }.sqlState)
        assertEquals("42803", assertThrows(PgException::class.java) { s.execute("select name, count(*) from t") }.sqlState)
        assertEquals("0A000", assertThrows(PgException::class.java) { s.execute("select name, count(*) from t group by name for update") }.sqlState)
        assertEquals("42601", assertThrows(PgException::class.java) { s.execute("selec 1") }.sqlState)
    }

    @Test fun updateDeleteReturning() {
        val s = Engine().connect()
        s.execute("create table t (id int primary key, v int)")
        s.execute("insert into t values (1, 10), (2, 20), (3, 30)")
        assertEquals(listOf(listOf(2, 21)), rows(s, "update t set v = v + 1 where id = 2 returning id, v"))
        assertEquals("DELETE 2", s.execute("delete from t where v > 20").single().tag)
        assertEquals(listOf(listOf(1, 10)), rows(s, "select * from t"))
    }

    @Test fun transactionsAreIsolatedAndRollBack() {
        val e = Engine(); val a = e.connect(); val b = e.connect()
        a.execute("create table t (id int primary key)")
        a.execute("begin"); a.execute("insert into t values (1)")
        assertEquals(emptyList<List<Any?>>(), rows(b, "select * from t"))      // uncommitted work is invisible
        b.execute("insert into t values (2)")                                    // another row does not block
        a.execute("commit")
        assertEquals(listOf(listOf(1), listOf(2)), rows(b, "select * from t order by id"))
        a.execute("begin"); a.execute("insert into t values (3)"); a.execute("rollback")
        assertEquals(2, rows(b, "select * from t").size)
        a.execute("begin"); assertThrows(PgException::class.java) { a.execute("insert into t values (1)") }
        assertEquals("25P02", assertThrows(PgException::class.java) { a.execute("select 1") }.sqlState)
        assertEquals("ROLLBACK", a.execute("commit").single().tag)
    }

    @Test fun ddlRollsBack() {
        val s = Engine().connect()
        s.execute("begin"); s.execute("create table t (id int)"); s.execute("rollback")
        assertEquals("42P01", assertThrows(PgException::class.java) { s.execute("select * from t") }.sqlState)
    }

    @Test fun secondWriterWaitsForTheFirstOnTheSameRow() {
        val e = Engine(); val a = e.connect(); val b = e.connect()
        a.execute("create table t (id int primary key, v int)"); a.execute("insert into t values (1, 0)")
        a.execute("begin"); a.execute("update t set v = v + 1 where id = 1")
        val started = CountDownLatch(1); var result: List<List<Any?>>? = null
        val th = thread { started.countDown(); result = rows(b, "update t set v = v + 10 where id = 1 returning v") }
        started.await(); Thread.sleep(150)
        assertTrue(th.isAlive, "the second writer should be waiting")
        a.execute("commit"); th.join(5000)
        assertEquals(listOf(listOf(11)), result)       // re-evaluated on the committed row: 1 + 10
    }

    @Test fun parametersAreInferredFromContext() {
        val s = Engine().connect()
        s.execute("create table t (id bigint primary key, name text)")
        val p = s.prepare("insert into t values (\$1, \$2)")
        assertEquals(listOf("bigint", "text"), p.paramTypes.map { it.name })
        s.execute(p, listOf(7L, "x"))
        val q = s.prepare("select name from t where id = \$1")
        assertEquals("bigint", q.paramTypes.single().name)
        assertEquals(listOf("x"), (s.execute(q, listOf(7L)) as Result.Rows).rows.map { it[0] })
    }

    @Test fun joinsAndAggregates() {
        val s = Engine().connect()
        s.execute("create table a (id int primary key, g text)"); s.execute("create table b (id int primary key, aid int, v int)")
        s.execute("insert into a values (1, 'x'), (2, 'y'), (3, 'x')"); s.execute("insert into b values (1, 1, 10), (2, 1, 20), (3, 2, 5)")
        assertEquals(listOf(listOf(1, 10), listOf(1, 20), listOf(2, 5)), rows(s, "select a.id, b.v from a join b on a.id = b.aid order by b.id"))
        assertEquals("[[1, 2, 30], [2, 1, 5], [3, 0, null]]", rows(s, "select a.id, count(b.id), sum(b.v) from a left join b on b.aid = a.id group by a.id order by 1").toString()); println("TYPES " + rows(s, "select a.id, count(b.id), sum(b.v) from a left join b on b.aid = a.id group by a.id order by 1")[0].map { it?.javaClass?.simpleName })
        assertEquals(listOf(listOf("x", 2L), listOf("y", 1L)), rows(s, "select g, count(*) from a group by g having count(*) > 0 order by g"))
        assertEquals(listOf(listOf(3L, PgNumeric.Finite(BigDecimal("11.6666666666666667")))), rows(s, "select count(*), avg(v) from b where v is not null"))
        assertEquals(listOf(listOf("x"), listOf("y")), rows(s, "select distinct g from a order by g"))
        assertEquals(listOf(listOf(1, 1, 10)), rows(s, "select id, id, v from a join b using (id) where v = 10"))
    }

    @Test fun foreignKeysSequencesAlter() {
        val s = Engine().connect()
        s.execute("create table p (id int primary key, n text)")
        s.execute("create table c (id bigint generated always as identity primary key, pid int references p(id) on delete cascade, v int check (v > 0))")
        s.execute("insert into p values (1, 'a'), (2, 'b')")
        s.execute("insert into c (pid, v) values (1, 5), (1, 6), (2, 7)")
        assertEquals("23503", assertThrows(PgException::class.java) { s.execute("insert into c (pid, v) values (9, 1)") }.sqlState)
        assertEquals("23514", assertThrows(PgException::class.java) { s.execute("insert into c (pid, v) values (1, 0)") }.sqlState)
        assertEquals("428C9", assertThrows(PgException::class.java) { s.execute("insert into c (id, pid, v) values (50, 1, 1)") }.sqlState)
        s.execute("delete from p where id = 1")
        assertEquals(listOf(listOf(3L)), rows(s, "select id from c"))
        s.execute("create sequence q start 10 increment 5"); assertEquals(listOf(listOf(10L)), rows(s, "select nextval('q')")); assertEquals(listOf(listOf(15L)), rows(s, "select nextval('q')"))
        s.execute("alter table p add column extra int default 7, add constraint p_n_u unique (n)")
        assertEquals(listOf(listOf(2, "b", 7)), rows(s, "select * from p"))
        assertEquals("23505", assertThrows(PgException::class.java) { s.execute("insert into p (id, n) values (5, 'b')") }.sqlState)
        assertEquals("2BP01", assertThrows(PgException::class.java) { s.execute("drop table p") }.sqlState)
        s.execute("drop table p cascade")
        s.execute("truncate c restart identity"); s.execute("insert into c (pid, v) values (null, 1)")
        assertEquals(listOf(listOf(1L)), rows(s, "select id from c"))
    }

    @Test fun caseAndSubqueries() {
        val s = Engine().connect()
        s.execute("create table a (id int primary key, g text)"); s.execute("create table b (id int primary key, aid int, v int)")
        s.execute("insert into a values (1, 'x'), (2, 'y'), (3, 'x')"); s.execute("insert into b values (1, 1, 10), (2, 1, 20), (3, 2, 5)")
        assertEquals("[[1, big], [2, small], [3, small]]", rows(s, "select id, case when id = 1 then 'big' else 'small' end from a order by id").toString())
        assertEquals("[[x], [y], [x]]", rows(s, "select case g when 'x' then 'x' when 'y' then 'y' end from a order by id").toString())
        assertEquals("[[1], [2]]", rows(s, "select id from a where id in (select aid from b) order by id").toString())
        assertEquals("[[3]]", rows(s, "select id from a where id not in (select aid from b) order by id").toString())
        assertEquals("[[1], [2]]", rows(s, "select id from a where exists (select 1 from b where b.aid = a.id) order by id").toString())
        assertEquals("[[1, 30], [2, 5], [3, null]]", rows(s, "select id, (select sum(v) from b where b.aid = a.id) from a order by id").toString())
        assertEquals("[[1]]", rows(s, "select id from a where id = (select min(aid) from b)").toString())
        assertEquals("[[2]]", rows(s, "select id from a where id > all (select aid from b where aid < 2) and id < 3").toString())
        assertEquals("21000", assertThrows(PgException::class.java) { s.execute("select (select aid from b) from a") }.sqlState)
        s.execute("update b set v = v + 1 where aid in (select id from a where g = 'y')")
        assertEquals("[[6]]", rows(s, "select v from b where id = 3").toString())
    }

    @Test fun windowsArraysRegex() {
        val s = Engine().connect()
        s.execute("create table w (g text, v int)"); s.execute("insert into w values ('a', 3), ('a', 1), ('a', 1), ('b', 5)")
        assertEquals("[[a, 1, 1, 1], [a, 1, 2, 1], [a, 3, 3, 3], [b, 5, 1, 1]]", rows(s, "select g, v, row_number() over (partition by g order by v), rank() over (partition by g order by v) from w order by g, v, 3").toString())
        assertEquals("[[a, 5], [a, 5], [a, 5], [b, 5]]", rows(s, "select g, sum(v) over (partition by g) from w order by g").toString())
        assertEquals("[[a, 1, 2], [a, 1, 2], [a, 3, 5], [b, 5, 5]]", rows(s, "select g, v, sum(v) over (partition by g order by v) from w order by g, v").toString())
        assertEquals("[[[pg_catalog, public]]]", rows(s, "select current_schemas(true)").toString())
        assertEquals("[[true, false, true]]", rows(s, "select 'abc' ~ '^a', 'abc' ~ '^b', 'ABC' ~* 'b'").toString())
        assertEquals("[[true, false, true]]", rows(s, "select 'a' = any(array['a','b']), 'c' = any(array['a','b']), 'c' <> all(array['a','b'])").toString())
        val ints = com.sunbeamforce.lethe.engine.types.ArrayType(com.sunbeamforce.lethe.engine.types.Int4)
        assertEquals("{1,2,NULL}", ints.format(ints.parse("{1, 2, NULL}")))
        assertEquals(listOf(1, 2, null), ints.decode(ints.encode(listOf(1, 2, null))))
    }

    @Test fun savepoints() {
        val e = Engine(); val a = e.connect(); val b = e.connect()
        a.execute("create table t (id int primary key, v text)")
        a.execute("begin"); a.execute("insert into t values (1, 'one')")
        a.execute("savepoint s1"); a.execute("insert into t values (2, 'two')"); a.execute("update t set v = 'ONE' where id = 1")
        assertEquals("[[1, ONE], [2, two]]", rows(a, "select * from t order by id").toString())
        a.execute("rollback to savepoint s1")
        assertEquals("[[1, one]]", rows(a, "select * from t order by id").toString())
        // an error inside a savepoint is recoverable
        a.execute("savepoint s2"); assertThrows(PgException::class.java) { a.execute("insert into t values (1, 'dup')") }
        assertEquals("E", a.transactionStatus.toString())
        a.execute("rollback to s2"); assertEquals("T", a.transactionStatus.toString())
        a.execute("insert into t values (3, 'three')"); a.execute("release savepoint s1")
        assertEquals("[]", rows(b, "select * from t").toString())
        a.execute("commit")
        assertEquals("[[1, one], [3, three]]", rows(b, "select * from t order by id").toString())
        // a rolled-back savepoint's DDL goes away too
        b.execute("begin"); b.execute("savepoint x"); b.execute("create table u (a int)"); b.execute("rollback to x")
        assertEquals("42P01", assertThrows(PgException::class.java) { b.execute("select * from u") }.sqlState)
    }

    @Test fun lockTimeoutGivesUpWaiting() {
        val e = Engine(); val a = e.connect(); val b = e.connect()
        a.execute("create table t (id int primary key, v int)"); a.execute("insert into t values (1, 0)")
        a.execute("begin"); a.execute("update t set v = 1 where id = 1")
        b.execute("set lock_timeout = '150ms'")
        val ex = assertThrows(PgException::class.java) { b.execute("update t set v = 2 where id = 1") }
        assertEquals("55P03", ex.sqlState)
        a.execute("rollback")
        assertEquals("UPDATE 1", b.execute("update t set v = 3 where id = 1").single().tag)
    }

    @Test fun deadlockIsDetectedAfterTheDeadlockTimeout() {
        val e = Engine(); val a = e.connect(); val b = e.connect()
        a.execute("create table t (id int primary key, v int)"); a.execute("insert into t values (1, 0), (2, 0)")
        a.execute("set deadlock_timeout = '80ms'"); b.execute("set deadlock_timeout = '80ms'")
        a.execute("begin"); b.execute("begin")
        a.execute("update t set v = 1 where id = 1"); b.execute("update t set v = 1 where id = 2")
        var aError: PgException? = null
        val th = thread { try { a.execute("update t set v = 2 where id = 2") } catch (x: PgException) { aError = x } }
        Thread.sleep(30)                                             // a is waiting for b; the cycle completes when b asks for a's row
        val start = System.nanoTime()
        val bResult = try { b.execute("update t set v = 2 where id = 1").single().tag } catch (x: PgException) { "ERR ${x.sqlState}" }
        th.join(5000)
        // exactly one of the two sessions is chosen as the victim, and the other one's statement completes
        val victims = listOfNotNull(aError?.sqlState, if (bResult.startsWith("ERR")) bResult.removePrefix("ERR ") else null)
        assertEquals(listOf("40P01"), victims, "one victim, a=${aError?.sqlState} b=$bResult")
        assertTrue((System.nanoTime() - start) / 1_000_000 < 3000, "resolved by the deadlock timeout, not by waiting for a client")
    }

    @Test fun serializableIsAcceptedAndASkewedPairOfTransactionsCannotBothCommit() {
        val engine = Engine(); val a = engine.connect(); val b = engine.connect()
        a.execute("create table doctors (id int primary key, oncall boolean)"); a.execute("insert into doctors values (1, true), (2, true)")
        a.execute("begin isolation level serializable"); b.execute("begin isolation level serializable")
        assertEquals("serializable", a.execute("show transaction_isolation").single().let { (it as Result.Rows).rows.single()[0] })
        a.execute("select count(*) from doctors where oncall"); b.execute("select count(*) from doctors where oncall")
        a.execute("update doctors set oncall = false where id = 1"); b.execute("update doctors set oncall = false where id = 2")
        a.execute("commit")
        assertEquals("40001", assertThrows(PgException::class.java) { b.execute("commit") }.sqlState)
    }

    @Test fun injectedFaultsFailTheMatchingStatementsOnce() {
        val s = Engine().connect()
        s.execute("create table t (id int primary key, v int)"); s.execute("insert into t values (1, 0)")
        s.execute("select lethe_inject_fault('40001', 'update t', 2)")
        s.execute("select * from t")                                              // does not match
        for (i in 1..2) assertEquals("40001", assertThrows(PgException::class.java) { s.execute("update t set v = v + 1") }.sqlState)
        s.execute("update t set v = v + 1")                                        // used up
        assertEquals(1, (s.execute("select v from t").single() as Result.Rows).rows.single()[0])
        // a fault inside a transaction aborts it like any other error
        s.execute("select lethe_inject_fault('40P01')")
        s.execute("begin")
        assertEquals("40P01", assertThrows(PgException::class.java) { s.execute("select 1") }.sqlState)
        assertEquals("25P02", assertThrows(PgException::class.java) { s.execute("select 1") }.sqlState)
        s.execute("rollback")
        s.execute("select lethe_inject_fault('55P03', 'never matches here')"); s.execute("select lethe_clear_faults()")
        s.execute("select 1")
    }
}
