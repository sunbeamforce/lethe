// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.server

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import com.sunbeamforce.lethe.engine.types.TextCollation
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException

/**
 * No statement may end a connection (plan M10, workstream W11). Each case is a statement from PostgreSQL's own regression suite that used to kill Lethe's connection
 * thread with a StackOverflowError or an OutOfMemoryError; PostgreSQL raises a named error and the session goes on, and so must Lethe: the right SQLSTATE, and the same
 * connection answers the next statement.
 */
class CrashSafetyTest {
    private fun connect(s: LetheServer): Connection = DriverManager.getConnection(s.jdbcUrl, "u", "p")

    private fun failsWith(c: Connection, state: String, sql: String) {
        val e = try { c.createStatement().use { it.execute(sql) }; null } catch (e: SQLException) { e }
        assertEquals(state, e?.sqlState, "SQLSTATE of: ${sql.take(80)} (${e?.message?.lines()?.first()})")
        c.createStatement().use { st -> st.executeQuery("select 42").use { rs -> rs.next(); assertEquals(42, rs.getInt(1), "the connection must answer after: ${sql.take(60)}") } }
    }

    @Test fun infiniteRecursionIsAStackDepthError() = LetheServer().use { s -> connect(s).use { c ->
        c.createStatement().use { it.execute("create function infinite_recurse() returns int as 'select infinite_recurse()' language sql") }
        failsWith(c, "54001", "select infinite_recurse()")
    } }

    @Test fun deeplyNestedJsonIsAStackDepthError() = LetheServer().use { s -> connect(s).use { c ->
        c.createStatement().use { it.execute("set max_stack_depth = '100kB'") }
        failsWith(c, "54001", "select repeat('[', 10000)::json")
        failsWith(c, "54001", "select repeat('[', 10000)::jsonb")
        failsWith(c, "54001", "select repeat('{\"a\":', 10000)::jsonb")
    } }

    @Test fun hugeArraySubscriptIsAProgramLimitError() = LetheServer().use { s -> connect(s).use { c ->
        c.createStatement().use { it.execute("create table arr_pk_tbl (pk int4 primary key, f1 int[])") }
        c.createStatement().use { it.execute("insert into arr_pk_tbl values (10, '[-2147483648:-2147483647]={1,2}')") }
        failsWith(c, "54000", "update arr_pk_tbl set f1[2147483647] = 42 where pk = 10")
    } }

    @Test fun anEndlessSeriesWithALimitDoesNotKillTheConnection() = LetheServer().use { s -> connect(s).use { c ->
        // PostgreSQL returns the first rows; Lethe must at least not lose the connection (an error or the rows, never a dead connection)
        val ok = try { c.createStatement().use { st -> st.executeQuery("select generate_series('2022-01-01 00:00'::timestamp, 'infinity'::timestamp, '1 month'::interval) limit 10").use { rs -> var n = 0; while (rs.next()) n++; n == 10 } } }
                 catch (e: SQLException) { e.sqlState == "53200" || e.sqlState == "54000" }
        assertTrue(ok)
        c.createStatement().use { st -> st.executeQuery("select 42").use { rs -> rs.next(); assertEquals(42, rs.getInt(1)) } }
    } }
}

class CopyOfDmlTest {
    @Test fun copyOfInsertReturningWritesTheRows() = LetheServer().use { s ->
        DriverManager.getConnection(s.jdbcUrl, "u", "p").use { c ->
            c.createStatement().use { it.execute("create table copydml_test (id serial, t text)") }
            val out = java.io.StringWriter()
            val mgr = org.postgresql.copy.CopyManager(c.unwrap(org.postgresql.core.BaseConnection::class.java))
            assertEquals(1L, mgr.copyOut("copy (insert into copydml_test (t) values ('f') returning id, t) to stdout", out))
            assertEquals("1\tf\n", out.toString())
            val e = try { mgr.copyOut("copy (insert into copydml_test (t) values ('g')) to stdout", java.io.StringWriter()); null } catch (e: SQLException) { e }
            assertEquals("0A000", e?.sqlState)
            c.createStatement().use { st -> st.executeQuery("select count(*) from copydml_test").use { rs -> rs.next(); assertEquals(1, rs.getInt(1)) } }
        }
    }
}

class DropColumnPartitionKeyTest {
    @Test fun droppingAnEarlierColumnKeepsThePartitionKeyRight() = LetheServer().use { s ->
        DriverManager.getConnection(s.jdbcUrl, "u", "p").use { c ->
            c.createStatement().use { st ->
                st.execute("create table p (b int, junk int, a int) partition by range (a, b)")
                st.execute("alter table p drop column junk")
                st.execute("create table p1 (b int, a int)")
                st.execute("alter table p attach partition p1 for values from (0,0) to (10,10)")
                st.execute("insert into p values (1, 2)")
                st.executeQuery("select count(*) from p1").use { rs -> rs.next(); assertEquals(1, rs.getInt(1)) }
                val e = try { st.execute("alter table p drop column a"); null } catch (e: SQLException) { e }
                assertEquals("42P16", e?.sqlState)
            }
        }
    }
}

class SetOfTableFunctionTest {
    private fun rows(c: Connection, sql: String): List<String> =
        c.createStatement().use { st -> st.executeQuery(sql).use { rs -> buildList { while (rs.next()) add("${rs.getInt(1)}:${rs.getString(2)}") } } }

    @Test fun returnsSetofTableAnswersSelectStar() = LetheServer().use { s -> DriverManager.getConnection(s.jdbcUrl, "u", "p").use { c ->
        c.createStatement().use { st ->
            st.execute("create table t1 (a int, b text)")
            st.execute("insert into t1 values (1,'x'),(2,'y')")
            st.execute("create function viaLoop() returns setof t1 as 'DECLARE rec RECORD; BEGIN FOR rec IN select * from t1 order by a LOOP RETURN NEXT rec; END LOOP; RETURN; END;' language plpgsql")
            st.execute("create function viaQuery() returns setof t1 as 'BEGIN RETURN QUERY select * from t1 order by a; END;' language plpgsql")
            st.execute("create function viaRow() returns setof t1 as \$\$\ndeclare r t1;\nbegin\n  r.a := 7; r.b := 'z';\n  return next r;\nend \$\$ language plpgsql")
        }
        assertEquals(listOf("1:x", "2:y"), rows(c, "select * from viaLoop()"))
        assertEquals(listOf("1:x", "2:y"), rows(c, "select * from viaQuery()"))
        assertEquals(listOf("7:z"), rows(c, "select * from viaRow()"))
        assertEquals(listOf("2:y"), rows(c, "select * from viaLoop() where a = 2"))
    } }
}

/** Statements from PostgreSQL's regression suite that used to end in an internal error (XX000); each now answers what PostgreSQL 16 answers. */
class FormerInternalErrorsTest {
    private fun scalar(c: Connection, sql: String): String? = c.createStatement().use { st -> st.executeQuery(sql).use { rs -> rs.next(); rs.getString(1) } }
    private fun state(c: Connection, sql: String): String? = try { c.createStatement().use { it.execute(sql) }; null } catch (e: SQLException) { e.sqlState }

    @Test fun answersLikePostgres() = LetheServer().use { s -> DriverManager.getConnection(s.jdbcUrl, "u", "p").use { c ->
        assertEquals("22P02", state(c, "select '\"\\u\"'::json"))
        assertEquals("22P02", state(c, "select '[1,2'::jsonb"))
        assertEquals("22P02", state(c, "select '[1,2'::json"))
        assertEquals("22023", state(c, "select regexp_instr('abcabcabc', 'a.c', 1, 1, 0, '', -1)"))
        assertEquals("22008", state(c, "select timestamp '294276-12-31 23:59:59' - timestamp '1999-12-23 19:59:04.224192'"))
        assertEquals("22008", state(c, "select '1 month 2146410 days'::interval * 1000.5002"))
        assertEquals("22008", state(c, "select timestamptz '294276-12-31 23:59:59 UTC' + interval '9223372036854775807 microseconds'"))
        assertEquals("22003", state(c, "select pg_size_bytes('1e1000000000000000000')"))
        assertEquals("Infinity", scalar(c, "select extract(epoch from date 'infinity')"))
        assertEquals(null, scalar(c, "select extract(month from timestamp 'infinity')"))
        assertEquals("'a' 'asd' 'w':5,6,12B,13A 'zxc'", scalar(c, "select setweight('a asd w:5,6,12B,13A zxc'::tsvector, 'c', array['a', 'zxc', '', null])"))
    } }

    @Test fun numericTypemods() = LetheServer().use { s -> DriverManager.getConnection(s.jdbcUrl, "u", "p").use { c ->
        c.createStatement().use { it.execute("create table n (a numeric(6,0), b numeric(3,0), c numeric(3,3), d numeric(3,-6), e numeric(3,6))") }
        assertEquals(null, state(c, "insert into n values (123456, 123, 0.123, 0.000123, 0.000000123)"))
        assertEquals("0.000000", scalar(c, "select e from n"))
        assertEquals("0", scalar(c, "select d from n"))
        assertEquals("22003", state(c, "insert into n values (1, 1, 0.1234, 1, 1)"))
    } }
}

/** `CREATE TABLE child PARTITION OF parent (column options) FOR VALUES ...`, checked against PostgreSQL 16. */
class PartitionOfColumnOptionsTest {
    private fun state(c: Connection, sql: String): String? = try { c.createStatement().use { it.execute(sql) }; null } catch (e: SQLException) { e.sqlState }
    private fun scalar(c: Connection, sql: String): String? = c.createStatement().use { st -> st.executeQuery(sql).use { rs -> rs.next(); rs.getString(1) } }

    @Test fun columnOptionsRefineThePartition() = LetheServer().use { s -> DriverManager.getConnection(s.jdbcUrl, "u", "p").use { c ->
        c.createStatement().use { it.execute("create table pc (a int, b int) partition by list (a)") }
        assertEquals("42701", state(c, "create table x1 partition of pc (b not null, b default 1) for values in (9)"))
        assertEquals("42703", state(c, "create table x2 partition of pc (zz not null) for values in (9)"))
        assertEquals(null, state(c, "create table pc1 partition of pc (b not null default 5, a primary key) for values in (1)"))
        assertEquals("5", scalar(c, "insert into pc1 (a) values (1) returning b"))          // the partition's own default applies only to a direct insert
        assertEquals("23502", state(c, "insert into pc values (1, null)"))
        assertEquals("23502", state(c, "insert into pc (a) values (1)"))          // through the parent the parent's default (none) is used
        assertEquals("23505", state(c, "insert into pc1 values (1, 6)"))
        assertEquals(null, state(c, "create table pc2 partition of pc (b check (b > 0), constraint pc2_a check (a > 1)) for values in (2, 3)"))
        assertEquals("23514", state(c, "insert into pc values (2, 0)"))
        assertEquals("0A000", state(c, "create table id_parent (f1 date, f3 bigint generated always as identity) partition by range (f1)"
            .let { c.createStatement().use { st -> st.execute(it) }; "create table id_child partition of id_parent (f3 with options generated always as identity) for values from ('2016-07-01') to ('2016-08-01')" }))
    } }
}

class TidComparisonTest {
    private fun ctids(c: Connection, where: String): List<String> =
        c.createStatement().use { st -> st.executeQuery("select ctid::text from tidscan where $where order by ctid").use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } } }

    @Test fun ctidCanBeComparedAndFiltered() = LetheServer().use { s -> DriverManager.getConnection(s.jdbcUrl, "u", "p").use { c ->
        c.createStatement().use { it.execute("create table tidscan (id int)"); it.execute("insert into tidscan values (1), (2), (3)") }
        assertEquals(listOf("(0,1)"), ctids(c, "ctid = '(0,1)'"))
        assertEquals(listOf("(0,1)"), ctids(c, "'(0,1)' = ctid"))
        assertEquals(listOf("(0,1)", "(0,2)"), ctids(c, "ctid = any(array['(0,1)', '(0,2)']::tid[])"))
        assertEquals(listOf("(0,2)", "(0,3)"), ctids(c, "ctid >= '(0,2)'"))
        assertEquals(listOf("(0,1)", "(0,2)", "(0,3)"), ctids(c, "ctid < '(1,0)'"))
        assertEquals(listOf("(0,1)", "(0,3)"), ctids(c, "(id = 3 and ctid in ('(0,2)', '(0,3)')) or (ctid = '(0,1)' and id = 1)"))
    } }
}

/** RANGE frames over float and numeric keys with infinite and NaN values and offsets; expected rows are from PostgreSQL 16 (id:first:last, in id order). */
class RangeFrameSpecialValuesTest {
    private fun frames(c: Connection, col: String, order: String, frame: String): List<String> =
        c.createStatement().use { st ->
            st.executeQuery("select id, first_value(id) over w, last_value(id) over w from numerics window w as (order by $col $order range between $frame) order by id").use { rs ->
                buildList { while (rs.next()) add("${rs.getInt(1)}:${rs.getInt(2)}:${rs.getInt(3)}") } } }

    @Test fun specialValuesAndOffsets() = LetheServer().use { s -> DriverManager.getConnection(s.jdbcUrl, "u", "p").use { c ->
        c.createStatement().use { st ->
            st.execute("create table numerics (id int, f_float8 float8, f_numeric numeric)")
            st.execute("insert into numerics values (0,'-infinity','-infinity'),(1,-3,-3),(2,-1,-1),(3,0,0),(4,1.1,1.1),(5,1.12,1.12),(6,2,2),(7,100,100),(8,'infinity','infinity'),(9,'NaN','NaN')")
        }
        for (col in listOf("f_float8", "f_numeric")) {
            assertEquals(listOf("0:0:0", "1:1:1", "2:2:3", "3:2:3", "4:4:6", "5:4:6", "6:4:6", "7:7:7", "8:8:8", "9:9:9"), frames(c, col, "", "1 preceding and 1 following"))
            assertEquals(listOf("0:0:8", "1:0:8", "2:0:8", "3:0:8", "4:0:8", "5:0:8", "6:0:8", "7:0:8", "8:0:8", "9:9:9"), frames(c, col, "", "'inf' preceding and 'inf' following"))
            assertEquals(listOf("0:0:0", "1:0:1", "2:0:3", "3:0:3", "4:0:6", "5:0:6", "6:0:6", "7:0:7", "8:0:8", "9:9:9"), frames(c, col, "", "'inf' preceding and 1 following"))
            assertEquals(listOf("0:0:0", "1:1:0", "2:3:0", "3:3:0", "4:6:0", "5:6:0", "6:6:0", "7:7:0", "8:8:0", "9:9:9"), frames(c, col, "desc", "1 preceding and 'inf' following"))
            val e = try { frames(c, col, "", "1.1 preceding and 'NaN' following"); null } catch (e: SQLException) { e }
            assertEquals("22013", e?.sqlState)
        }
    } }
}

/** PL/pgSQL statements from PostgreSQL's regression suite that ended in an internal error; expected values are PostgreSQL 16's. */
class PlpgsqlFormerInternalErrorsTest {
    private fun scalar(c: Connection, sql: String): String? = c.createStatement().use { st -> st.executeQuery(sql).use { rs -> rs.next(); rs.getString(1) } }
    private fun column(c: Connection, sql: String): String = c.createStatement().use { st -> st.executeQuery(sql).use { rs -> rs.metaData.getColumnLabel(1) } }
    private fun state(c: Connection, sql: String): String? = try { c.createStatement().use { it.execute(sql) }; null } catch (e: SQLException) { e.sqlState }

    @Test fun outParametersAndSlicesAndCursors() = LetheServer().use { s -> DriverManager.getConnection(s.jdbcUrl, "u", "p").use { c ->
        c.createStatement().use { st ->
            st.execute("create function f1(in i int, out j int) as \$\$ begin j := i+1; return; end\$\$ language plpgsql")
            st.execute("create function f2(inout i int) as \$\$ begin i := i+1; end\$\$ language plpgsql")
            st.execute("create function fe1(anyarray) returns text as \$\$ declare x int[]; r text := ''; begin foreach x slice 1 in array \$1 loop r := r || x::text || ';'; end loop; return r; end; \$\$ language plpgsql")
            st.execute("create function fe2(anyarray) returns text as \$\$ declare x int[]; r text := ''; begin foreach x slice 2 in array \$1 loop r := r || x::text || ';'; end loop; return r; end; \$\$ language plpgsql")
            st.execute("create function fe3(anyarray) returns void as \$\$ declare x int; begin foreach x slice 1 in array \$1 loop end loop; end; \$\$ language plpgsql")
            st.execute("create table partitioned_table (a int, b text)")
            st.execute("insert into partitioned_table values (2, 'x'), (1, 'y')")
            st.execute("create function list_a() returns setof partitioned_table.a%type as \$\$ declare row partitioned_table%rowtype; a_val partitioned_table.a%type; begin for row in select * from partitioned_table order by a loop a_val := row.a; return next a_val; end loop; return; end; \$\$ language plpgsql")
            st.execute("create function sc_test() returns setof integer as \$\$ declare c cursor for select * from generate_series(1, 10); x integer; begin open c; move forward all in c; fetch backward from c into x; if found then return next x; end if; close c; end; \$\$ language plpgsql")
        }
        assertEquals("43", scalar(c, "select f1(42)"))
        assertEquals("j", column(c, "select * from f1(42)"))
        assertEquals("43", scalar(c, "select f2(42)"))
        assertEquals("i", column(c, "select * from f2(42)"))
        assertEquals("{1,2,3,4};", scalar(c, "select fe1(array[1,2,3,4])"))
        assertEquals("{1,2};{3,4};", scalar(c, "select fe1(array[[1,2],[3,4]])"))
        assertEquals("{1,2};{3,4};", scalar(c, "select fe1(array[[[1,2]],[[3,4]]])"))
        assertEquals("{{1,2},{3,4}};", scalar(c, "select fe2(array[[1,2],[3,4]])"))
        assertEquals("{{1,2}};{{3,4}};", scalar(c, "select fe2(array[[[1,2]],[[3,4]]])"))
        assertEquals("2202E", state(c, "select fe2(array[1,2,3,4])"))
        assertEquals("42804", state(c, "select fe3(array[1,2])"))
        assertEquals("1", scalar(c, "select * from list_a() as t order by 1 limit 1"))
        assertEquals("10", scalar(c, "select * from sc_test()"))
    } }
}

class TriggerRecordFormatTest {
    @Test fun oldAndNewCanBeFormattedAsText() = LetheServer().use { s -> DriverManager.getConnection(s.jdbcUrl, "u", "p").use { c ->
        c.createStatement().use { st ->
            st.execute("create table target (tid int, balance int)")
            st.execute("create table log (line text)")
            st.execute("insert into target values (1, 10), (3, 30)")
            st.execute("create function trg() returns trigger language plpgsql as \$\$ begin insert into log values (format('%s -> %s', OLD, NEW)); return NEW; end \$\$")
            st.execute("create trigger t_bru before update on target for each row execute procedure trg()")
            st.execute("update target set balance = 0 where tid = 3")
            st.executeQuery("select line from log").use { rs -> rs.next(); assertEquals("(3,30) -> (3,0)", rs.getString(1)) }
        }
    } }
}

class CommentOnDomainConstraintTest {
    private fun state(c: Connection, sql: String): String? = try { c.createStatement().use { it.execute(sql) }; null } catch (e: SQLException) { e.sqlState }

    @Test fun commentOnConstraintOnDomain() = LetheServer().use { s -> DriverManager.getConnection(s.jdbcUrl, "u", "p").use { c ->
        c.createStatement().use { it.execute("create domain d1 as int"); it.execute("alter domain d1 add constraint c1 check (value > 0)") }
        assertEquals(null, state(c, "comment on constraint c1 on domain d1 is 'ok'"))
        assertEquals("42704", state(c, "comment on constraint nope on domain d1 is 'x'"))
        assertEquals("42704", state(c, "comment on constraint c1 on domain nodom is 'x'"))
        assertEquals(null, state(c, "comment on constraint c1 on domain d1 is null"))
    } }
}

class GrantOnLargeObjectTest {
    @Test fun isRefusedByName() = LetheServer().use { s -> DriverManager.getConnection(s.jdbcUrl, "u", "p").use { c ->
        val e = try { c.createStatement().use { it.execute("grant all on large object 1001 to public") }; null } catch (e: SQLException) { e }
        assertEquals("0A000", e?.sqlState)
        c.createStatement().use { st -> st.executeQuery("select 1").use { rs -> rs.next(); assertEquals(1, rs.getInt(1)) } }
    } }
}

/** More statements from PostgreSQL's regression suite that used to end in an internal error. */
class RemainingInternalErrorsTest {
    private fun scalar(c: Connection, sql: String): String? = c.createStatement().use { st -> st.executeQuery(sql).use { rs -> rs.next(); rs.getString(1) } }
    private fun state(c: Connection, sql: String): String? = try { c.createStatement().use { it.execute(sql) }; null } catch (e: SQLException) { e.sqlState }

    @Test fun answersLikePostgresOrRefusesByName() = LetheServer().use { s -> DriverManager.getConnection(s.jdbcUrl, "u", "p").use { c ->
        // a partition bound may call current_timestamp; the row goes to the partition whose range holds it
        c.createStatement().use { st ->
            st.execute("create table vol (partkey timestamp) partition by range (partkey)")
            st.execute("create table vol1 partition of vol for values from (minvalue) to (current_timestamp)")
            st.execute("create table vol2 partition of vol for values from (current_timestamp) to (maxvalue)")
            st.execute("insert into vol values (current_timestamp)")
            st.executeQuery("select count(*) from vol2").use { rs -> rs.next(); assertEquals(1, rs.getInt(1)) }
        }
        assertEquals("42P20", state(c, "select rank() over (order by rank() over (order by random()))"))
        assertEquals("0A000", state(c, "select generate_series(1, generate_series(1, 3))"))
        c.createStatement().use { it.execute("create table point_tbl (f1 point)"); it.execute("insert into point_tbl values ('(10,10)')") }
        assertEquals("(10,10)", scalar(c, "update point_tbl set f1[0] = null where f1::text = '(10,10)'::point::text returning f1"))
    } }
}

/** The default text collation (ADR 0023): an en_US-like order, with `-Dlethe.collation=C` and `COLLATE "C"` for byte order. */
class DefaultCollationTest {
    private fun order(c: Connection, sql: String): List<String> =
        c.createStatement().use { st -> st.executeQuery(sql).use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } } }

    private fun withDefault(name: String?, body: () -> Unit) {
        try { TextCollation.overrideForTests(name ?: "en_US"); body() } finally { TextCollation.overrideForTests(null) }
    }

    @Test fun enUsIsTheDefaultAndCIsOneProperty() = LetheServer().use { s -> DriverManager.getConnection(s.jdbcUrl, "u", "p").use { c ->
        c.createStatement().use { st ->
            st.execute("create table w (x text, y text collate \"C\")")
            st.execute("insert into w select v, v from unnest(array['b','A','a','B','Z','é','e']) as v")
        }
        // the values PostgreSQL 16 returns with en_US.utf8 and with C for the same data
        withDefault(null) {
            assertEquals(listOf("a", "A", "b", "B", "e", "é", "Z"), order(c, "select x from w order by x"))
            assertEquals(listOf("A", "B", "Z", "a", "b", "e", "é"), order(c, "select x from w order by x collate \"C\""))
            assertEquals(listOf("A", "B", "Z", "a", "b", "e", "é"), order(c, "select y from w order by y"))          // a column declared COLLATE "C"
            assertEquals(listOf("a", "A", "b"), order(c, "select x from w where x between 'a' and 'b' order by x"))          // in en_US b sorts before B
            assertEquals("t", order(c, "select 'a' < 'B'").single())
            assertEquals("f", order(c, "select 'a' < 'B' collate \"C\"").single())
            assertEquals("f", order(c, "select 'a' = 'A'").single())          // equality stays bytewise
        }
        withDefault("C") { assertEquals(listOf("A", "B", "Z", "a", "b", "e", "é"), order(c, "select x from w order by x")) }
    } }

    @Test fun catalogNamesStayInByteOrder() = LetheServer().use { s -> DriverManager.getConnection(s.jdbcUrl, "u", "p").use { c ->
        c.createStatement().use { st -> st.execute("create table \"B1\" (a int)"); st.execute("create table a1 (a int)"); st.execute("create table b1 (a int)") }
        withDefault(null) { assertEquals(listOf("B1", "a1", "b1"), order(c, "select relname from pg_class where relname in ('B1','a1','b1') order by relname")) }
    } }
}

/** The default collation against a real PostgreSQL 16 (glibc `en_US.utf8`): the file holds 360 strings in the order that server returned them (ORDER BY x, ties by byte order). */
class CollationAgainstGlibcTest {
    private val expected: List<String> = CollationAgainstGlibcTest::class.java.getResourceAsStream("/collation/glibc-en_US-order.txt")!!.readBytes().toString(Charsets.UTF_8).split("\n").dropLast(1).map { it.removeSuffix("\r") }          // a Windows checkout may turn the line ends into CR LF

    private fun lethesOrder(c: Connection): List<String> {
        c.createStatement().use { it.execute("create table s (x text)") }
        c.prepareStatement("insert into s values (?)").use { ps -> for (v in expected.shuffled(java.util.Random(7))) { ps.setString(1, v); ps.addBatch() }; ps.executeBatch() }
        return c.createStatement().use { st -> st.executeQuery("select x from s order by x").use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } } }
    }

    private fun agreement(ours: List<String>, theirs: List<String>, keep: (String) -> Boolean): Double {
        val a = ours.filter(keep); val pos = theirs.withIndex().associate { it.value to it.index }
        var agree = 0L; var total = 0L
        for (i in a.indices) for (j in i + 1 until a.size) { total++; if (pos.getValue(a[i]) < pos.getValue(a[j])) agree++ }
        return agree.toDouble() / total
    }

    @Test fun orderingAgreesWithGlibcEnUs() {
        try {
            TextCollation.overrideForTests("en_US")
            LetheServer().use { s -> DriverManager.getConnection(s.jdbcUrl, "u", "p").use { c ->
                val ours = lethesOrder(c)
                assertEquals(expected.size, ours.size)
                val letters = Regex("[A-Za-z\u00C0-\u00D6\u00D8-\u00F6\u00F8-\u00FF]+")          // letters only: not the multiplication and division signs between them
                val letterAgreement = agreement(ours, expected) { letters.matches(it) }
                // letters, case and accents are ordered as glibc orders them, bar the one pair of the sample where case meets the sharp s expansion ("Strasse" before "stra\u00DFe" in glibc)
                org.junit.jupiter.api.Assertions.assertTrue(letterAgreement >= 0.999, "pairwise agreement with glibc on letters is $letterAgreement")
                val all = agreement(ours, expected) { true }
                org.junit.jupiter.api.Assertions.assertTrue(all >= 0.94, "pairwise agreement with glibc on punctuation-heavy text is $all (ADR 0023: about 95%)")
            } }
        } finally { TextCollation.overrideForTests(null) }
    }

    @Test fun databaseReportsItsCollation() = LetheServer().use { s -> DriverManager.getConnection(s.jdbcUrl, "u", "p").use { c ->
        try {
            TextCollation.overrideForTests("en_US")
            assertEquals("en_US.utf8", c.createStatement().use { st -> st.executeQuery("select datcollate from pg_database where datname = current_database()").use { rs -> rs.next(); rs.getString(1) } })
            TextCollation.overrideForTests("C")
            assertEquals("C", c.createStatement().use { st -> st.executeQuery("select datcollate from pg_database where datname = current_database()").use { rs -> rs.next(); rs.getString(1) } })
        } finally { TextCollation.overrideForTests(null) }
    } }
}

/** One test per finding of the review of the 0.2 work. */
class ReviewFindingsTest {
    private fun rows(c: Connection, sql: String): List<String> = c.createStatement().use { st -> st.executeQuery(sql).use { rs -> buildList { while (rs.next()) add(rs.getString(1)) } } }
    private fun state(c: Connection, sql: String): String? = try { c.createStatement().use { it.execute(sql) }; null } catch (e: SQLException) { e.sqlState }

    @Test fun collationRules() = LetheServer().use { s -> DriverManager.getConnection(s.jdbcUrl, "u", "p").use { c ->
        try {
            TextCollation.overrideForTests("en_US")
            c.createStatement().use { st ->
                st.execute("create table t (a text collate \"C\", id int)")
                st.execute("insert into t values ('a', 1), ('B', 2)")
                st.execute("create view v as select a from t")
                st.execute("create table u (id int, b text)")
                st.execute("insert into u values (1, 'x'), (2, 'y')")
            }
            // an explicit COLLATE beats the column's own; two different explicit ones are an error
            assertEquals(listOf("t"), rows(c, "select a > 'b' collate \"en_US\" from t where id = 2"))          // 'B' > 'b' only in en_US (in C it is false)
            assertEquals("42P21", state(c, "select 'a' collate \"C\" < 'b' collate \"en_US\""))
            // the column's collation survives a view, a subquery, a CTE and a join
            val bytewise = listOf("B", "a")
            assertEquals(bytewise, rows(c, "select a from t order by a"))
            assertEquals(bytewise, rows(c, "select a from v order by a"))
            assertEquals(bytewise, rows(c, "select a from (select a from t) s order by a"))
            assertEquals(bytewise, rows(c, "with w as (select a from t) select a from w order by a"))
            assertEquals(bytewise, rows(c, "select t.a from t join u on u.id = t.id order by t.a"))
            // min and max use it too
            assertEquals(listOf("a"), rows(c, "select max(a) from t"))
            assertEquals(listOf("B"), rows(c, "select min(a) from t"))
            assertEquals(listOf("B"), rows(c, "select max(a collate \"en_US\") from t"))
        } finally { TextCollation.overrideForTests(null) }
    } }

    @Test fun partitionOfOptionsAreNotDroppedSilently() = LetheServer().use { s -> DriverManager.getConnection(s.jdbcUrl, "u", "p").use { c ->
        c.createStatement().use { st -> st.execute("create table other (id int primary key)"); st.execute("create table pp (a int, b int) partition by list (a)") }
        assertEquals("0A000", state(c, "create table pp1 partition of pp (b references other (id)) for values in (1)"))
        assertEquals(null, state(c, "create table pp2 partition of pp (b collate \"C\") for values in (2)"))
    } }

    @Test fun percentTypeIsOnlyAcceptedAsAReturnType() = LetheServer().use { s -> DriverManager.getConnection(s.jdbcUrl, "u", "p").use { c ->
        c.createStatement().use { it.execute("create table tt (col int)") }
        assertEquals("42601", state(c, "create table t2 (a tt.col%type)"))          // PostgreSQL too: %TYPE is not allowed in a column definition
        assertEquals("0A000", state(c, "create function f(x tt.col%type) returns int language sql as 'select 1'"))
    } }

    @Test fun deepRecursionIsReportedAndTheSessionSurvives() = LetheServer().use { s -> DriverManager.getConnection(s.jdbcUrl, "u", "p").use { c ->
        c.createStatement().use { st ->
            st.execute("create table r (x int)")
            st.execute("create function rec() returns int as 'select rec()' language sql")
        }
        c.autoCommit = false
        assertEquals("54001", state(c, "select rec()"))
        c.rollback()
        c.autoCommit = true
        assertEquals(listOf("1"), rows(c, "select 1"))
    } }
}
