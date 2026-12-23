// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.sql

import com.sunbeamforce.lethe.sql.Expr.Const.Kind
import com.sunbeamforce.lethe.sql.Statement.*
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AstBuilderTest {
    private fun one(sql: String): Statement = ((AstBuilder.parse(sql) as ParseOutcome.Ok).value).single()

    @Test fun createTable() {
        val s = one("create table if not exists s.t (id bigserial primary key, name varchar(20) not null default 'x', n numeric(10,2), tags text[], unique (name, n))") as CreateTable
        assertEquals(QName("s", "t"), s.name); assertTrue(s.ifNotExists)
        assertEquals(listOf("id", "name", "n", "tags"), s.columns.map { it.name })
        assertEquals(TypeRef("bigserial"), s.columns[0].type); assertTrue(s.columns[0].primaryKey && s.columns[0].notNull)
        assertEquals(TypeRef("varchar", listOf(20)), s.columns[1].type); assertEquals(Expr.Const(Kind.STRING, "x"), s.columns[1].default)
        assertEquals(TypeRef("numeric", listOf(10, 2)), s.columns[2].type)
        assertTrue(s.columns[3].type.isArray)
        assertEquals(listOf(TableConstraint.Unique(listOf("name", "n"), null)), s.constraints)
    }

    @Test fun publicationStatements() {
        val create = one("create publication p for table only a, b *, tables in schema s with (publish = 'insert')") as CreatePublication
        assertEquals("p", create.name)
        assertEquals(listOf("TABLE", "TABLE", "SCHEMA"), create.items.map { it.kind })
        assertEquals(listOf(false, true), create.items.take(2).map { it.descend })
        assertEquals(listOf(PublicationOption("publish", "insert")), create.options)
        assertTrue((one("create publication p for all tables") as CreatePublication).allTables)
        val alter = one("alter publication p drop table a") as AlterPublication
        assertEquals("DROP", alter.action)
        assertEquals("OPTIONS", (one("alter publication p set (publish_via_partition_root)") as AlterPublication).action)
        assertEquals(listOf("p", "q"), (one("drop publication if exists p, q") as DropPublication).names)
        assertTrue((one("create publication p for table a where (id > 1)") as CreatePublication).items.single().filtered)
    }

    @Test fun foreignDataStatements() {
        val wrapper = one("create foreign data wrapper w handler h no validator options (a '1', b '2')") as CreateForeignDataWrapper
        assertEquals(FdwFunction(true, QName(null, "h")), wrapper.handler)
        assertEquals(FdwFunction(true, null), wrapper.validator)
        assertEquals(listOf(ForeignOption("a", "1", null), ForeignOption("b", "2", null)), wrapper.options)
        val altered = one("alter foreign data wrapper w options (add a '1', set b '2', drop c)") as AlterForeignDataWrapper
        assertEquals(FdwFunction(false, null), altered.handler)
        assertEquals(listOf("ADD", "SET", "DROP"), altered.options.map { it.action })
        val server = one("create server if not exists s type 't' version '1' foreign data wrapper w options (host 'h')") as CreateForeignServer
        assertEquals(listOf("s", "t", "1", "w"), listOf(server.name, server.type, server.version, server.wrapper))
        assertTrue(server.ifNotExists)
        assertEquals(AlterForeignServer("s", true, "2", emptyList()), one("alter server s version '2'"))
        assertEquals(CreateUserMapping("\$current_user", "s", false, emptyList()), one("create user mapping for current_user server s"))
        assertEquals(DropUserMapping("public", "s", true), one("drop user mapping if exists for public server s"))
        assertEquals(DropForeign("SERVER", listOf("a", "b"), false, true), one("drop server a, b cascade"))
        assertEquals(DropForeign("WRAPPER", listOf("w"), true, false), one("drop foreign data wrapper if exists w"))
    }

    @Test fun insertWithValuesParamsAndReturning() {
        val s = one("insert into t (name, n) values ('a', 1.5), (\$1, \$2) returning id, name as nm") as Insert
        assertEquals(listOf("name", "n"), s.columns)
        assertEquals(listOf(Expr.Const(Kind.STRING, "a"), Expr.Const(Kind.NUMERIC, "1.5")), s.rows!![0])
        assertEquals(listOf(Expr.Param(1), Expr.Param(2)), s.rows!![1])
        assertEquals(listOf(SelectItem.Item(Expr.ColumnRef(null, "id"), null), SelectItem.Item(Expr.ColumnRef(null, "name"), "nm")), s.returning)
    }

    @Test fun selectWithEverythingInSlice() {
        val s = one("select t.id, upper(name) as u, n + 1, x.* from t as x where id = \$1 and name is not null and k in (1,2) order by id desc nulls last limit 10 offset 2") as Select
        assertEquals(4, s.items.size)
        assertEquals(SelectItem.Star("x"), s.items[3])
        assertEquals(listOf(TableRef(QName(null, "t"), "x")), s.from)
        assertInstanceOf(Expr.And::class.java, s.where)
        assertEquals(listOf(OrderBy(Expr.ColumnRef(null, "id"), true, false)), s.orderBy)
        assertEquals(Expr.Const(Kind.INTEGER, "10"), s.limit); assertEquals(Expr.Const(Kind.INTEGER, "2"), s.offset)
    }

    @Test fun updateDeleteTransactionSetShow() {
        val u = one("update t set a = a + 1, b = null where id = 3 returning *") as Update
        assertEquals(listOf("a", "b"), u.set.map { it.column }); assertEquals(listOf(SelectItem.Star(null)), u.returning)
        assertEquals(Delete(TableRef(QName(null, "t"), null), Expr.Binary("=", Expr.ColumnRef(null, "id"), Expr.Const(Kind.INTEGER, "3")), emptyList()), one("delete from t where id = 3"))
        assertEquals(Transaction(Transaction.Kind.BEGIN), one("start transaction")); assertEquals(Transaction(Transaction.Kind.ROLLBACK), one("rollback"))
        assertEquals(SetVariable("timezone", listOf("UTC"), false), one("set time zone 'UTC'"))
        assertEquals(ShowVariable("server_version"), one("show server_version"))
        assertEquals(DropTable(listOf(QName(null, "a"), QName("s", "b")), true), one("drop table if exists a, s.b"))
    }

    @Test fun castsAndFunctions() {
        val s = one("select 1::int4, count(*), coalesce(a, 'z'), pg_catalog.lower('A')") as Select
        assertEquals(Expr.Cast(Expr.Const(Kind.INTEGER, "1"), TypeRef("int4")), (s.items[0] as SelectItem.Item).expr)
        assertEquals(Expr.Call(QName(null, "count"), emptyList(), true), (s.items[1] as SelectItem.Item).expr)
        assertInstanceOf(Expr.Coalesce::class.java, (s.items[2] as SelectItem.Item).expr)
        assertEquals(Expr.Call(QName(null, "lower"), listOf(Expr.Const(Kind.STRING, "A"))), (s.items[3] as SelectItem.Item).expr)
    }

    @Test fun columnDefinitionListsAreRead() {
        val f = (one("select * from f(x) as t(a int, b text)") as Select).from.single() as FunctionRef
        assertEquals(listOf("a" to TypeRef("int4"), "b" to TypeRef("text")).map { it.first }, f.columnDefs.map { it.first })
    }

    @Test fun unsupportedSyntaxIsNamed() {
        for ((sql, feature) in listOf("select a from t natural join u" to "NATURAL JOIN")) {
            val e = assertThrows(UnsupportedSyntax::class.java) { one(sql) }
            assertTrue(e.feature.contains(feature), "$sql -> ${e.feature}")
        }
    }

    @Test fun fromClauseForms() {
        val s = one("select * from t, unnest(array[1]) with ordinality as u(x, n), rows from (f(1), g(2)) as r") as Select
        val u = s.from[1] as FunctionRef
        assertTrue(u.ordinality); assertEquals(listOf("x", "n"), u.columnAliases)
        val r = s.from[2] as FunctionRef
        assertEquals(2, r.rowsFrom.size)
        val t = (one("select * from t tablesample system (50) repeatable (3)") as Select).from[0] as TableRef
        assertEquals("system", t.sample!!.method); assertTrue(t.sample!!.repeatable != null)
    }

    @Test fun joinsGroupingAndDistinct() {
        val s = one("select distinct a.x, count(*) from a join b on a.id = b.id left join c using (id) group by a.x having count(*) > 1") as Select
        assertTrue(s.distinct); assertEquals(1, s.groupBy.size); assertInstanceOf(Expr.Binary::class.java, s.having)
        val j = s.from.single() as Join
        assertEquals(JoinType.LEFT, j.type); assertEquals(listOf("id"), j.using)
        assertEquals(JoinType.INNER, (j.left as Join).type)
        assertEquals(JoinType.CROSS, ((one("select 1 from a cross join b") as Select).from.single() as Join).type)
    }

    @Test fun constraintsIdentityAndSequences() {
        val t = one("create table c (id bigint generated by default as identity (start with 10), pid int references p(id) on delete cascade, v int check (v > 0), constraint fk2 foreign key (id, pid) references q (a, b))") as CreateTable
        assertEquals(Identity(IdentityKind.BY_DEFAULT, SequenceOptions(start = 10)), t.columns[0].identity)
        assertEquals(TableConstraint.ForeignKey(listOf("pid"), QName(null, "p"), listOf("id"), FkAction.CASCADE, FkAction.NO_ACTION, null), t.columns[1].references)
        assertInstanceOf(Expr.Binary::class.java, t.columns[2].check)
        assertEquals(TableConstraint.ForeignKey(listOf("id", "pid"), QName(null, "q"), listOf("a", "b"), FkAction.NO_ACTION, FkAction.NO_ACTION, "fk2"), t.constraints.single())
        assertEquals(CreateSequence(QName(null, "s"), SequenceOptions(5, 3, 1, 100, true, cycleGiven = true), false), one("create sequence s start with 5 increment by 3 minvalue 1 maxvalue 100 cycle"))
        assertEquals(DropSequence(listOf(QName(null, "s1")), true), one("drop sequence if exists s1"))
        assertEquals(DropTable(listOf(QName(null, "a")), true, true), one("drop table if exists a cascade"))
    }

    @Test fun alterTableAndTruncateAndIndex() {
        val a = one("alter table t add column x int not null default 3, add constraint u unique (x), drop column y, alter column z set not null, alter column w set default 5, alter column v drop default") as AlterTable
        assertEquals(6, a.commands.size)
        assertInstanceOf(AlterCommand.AddColumn::class.java, a.commands[0]); assertEquals(AlterCommand.DropColumn("y", false), a.commands[2])
        assertEquals(AlterCommand.SetDefault("v", null), a.commands[5])
        assertEquals(RenameAny("TABLE", QName(null, "t"), "t2", false), one("alter table t rename to t2"))
        assertEquals(RenameAny("VIEW", QName(null, "v"), "v2", false), one("alter view v rename to v2"))
        assertEquals(RenameAny("MATERIALIZED VIEW", QName(null, "m"), "m2", true), one("alter materialized view if exists m rename to m2"))
        assertEquals(AlterTable(QName(null, "t"), listOf(AlterCommand.RenameColumn("a", "b")), false), one("alter table t rename column a to b"))
        assertEquals(Truncate(listOf(QName(null, "t")), true, false), one("truncate t restart identity"))
        assertEquals(CreateIndex("i", QName(null, "t"), listOf(IndexKey("a", null), IndexKey("b", null)), true, false), one("create unique index i on t (a, b)"))
        val ix = one("create unique index i on t (lower(a)) where active") as CreateIndex
        assertInstanceOf(Expr.Call::class.java, ix.keys[0].expr); assertEquals(Expr.ColumnRef(null, "active"), ix.where)
        assertEquals(ResetVariable(null), one("reset all"))
    }

    @Test fun lockingClauses() {
        val s = one("select * from t a join u b on true for update of a nowait for share of b skip locked for key share") as Select
        assertEquals(listOf(LockClause(LockStrength.UPDATE, listOf("a"), LockWait.NOWAIT), LockClause(LockStrength.SHARE, listOf("b"), LockWait.SKIP_LOCKED), LockClause(LockStrength.KEY_SHARE, emptyList(), LockWait.WAIT)), s.locking)
        assertEquals(LockStrength.NO_KEY_UPDATE, (one("select 1 from t for no key update") as Select).locking.single().strength)
    }

    @Test fun listenAndNotify() {
        assertEquals(Listen("mychan"), one("listen MyChan"))
        assertEquals(Listen("MyChan"), one("listen \"MyChan\""))
        assertEquals(Unlisten(null), one("unlisten *"))
        assertEquals(Unlisten("ch"), one("unlisten ch"))
        assertEquals(Notify("ch", null), one("notify ch"))
        assertEquals(Notify("ch", "it's"), one("notify ch, 'it''s'"))
    }

    @Test fun unsupportedDropsFailCleanly() {
        for (sql in listOf("drop rule x on t", "drop event trigger e", "drop operator class o using btree", "drop language l")) {
            val e = org.junit.jupiter.api.Assertions.assertThrows(UnsupportedSyntax::class.java, { one(sql) }, sql)
            assertTrue(e.feature.startsWith("DROP OBJECT_"), e.feature)
        }
    }

    @Test fun viewsAndEnums() {
        assertEquals(DropView(listOf(QName(null, "v"), QName("s", "w")), true, true), one("drop view if exists v, s.w cascade"))
        assertEquals(DropType(listOf(QName("public", "mood")), false, false), one("drop type public.mood"))
        assertEquals(CreateEnum(QName(null, "mood"), listOf("a", "b")), one("create type mood as enum ('a', 'b')"))
        assertEquals(AlterEnum(QName(null, "mood"), "c", "a", true, true), one("alter type mood add value if not exists 'c' after 'a'"))
        val v = one("create or replace view v (x, y) as select 1, 2") as CreateView
        assertEquals(listOf("x", "y"), v.columnNames); assertEquals(true, v.replace)
        assertEquals(TypeRef("public.mood"), ((one("select 'a'::public.mood") as Select).items.single() as SelectItem.Item).expr.let { (it as Expr.Cast).type })
    }

    @Test fun withLateralDistinctOnAndAggregateClauses() {
        val s = one("with x(a) as (select 1) select distinct on (a) a, count(*) filter (where a > 0), string_agg(b, ',' order by b desc) from x, lateral (select 2) y") as Select
        assertEquals(1, s.with.size); assertEquals(listOf("a"), s.with[0].columnNames); assertEquals(1, s.distinctOn.size)
        assertTrue((s.from[0] as Join).right.let { it is SubSelect && it.lateral })
        val agg = (s.items[2] as SelectItem.Item).expr as Expr.Call
        assertEquals(1, agg.aggOrder.size); assertTrue(agg.aggOrder[0].descending)
        assertEquals(true, ((s.items[1] as SelectItem.Item).expr as Expr.Call).filter != null)
    }

    @Test fun windowFramesAndNamedWindows() {
        val s = one("select sum(a) over (w rows between 2 preceding and current row exclude ties), rank() over w from t window w as (partition by b order by c)") as Select
        val f = ((s.items[0] as SelectItem.Item).expr as Expr.Call).over!!
        assertEquals(1, f.partitionBy.size); assertEquals(1, f.orderBy.size)
        assertEquals(Expr.FrameMode.ROWS, f.frame!!.mode); assertEquals(Expr.FrameBound.Kind.PRECEDING, f.frame!!.start.kind); assertEquals(Expr.FrameExclude.TIES, f.frame!!.exclude)
        assertEquals(1, ((s.items[1] as SelectItem.Item).expr as Expr.Call).over!!.orderBy.size)
        val e = assertThrows(SemanticError::class.java) { one("select rank() over nosuch from t") }
        assertEquals("42704", e.sqlState)
    }

    @Test fun functionsAndDo() {
        val c = one("create or replace function f(a int, b text default 'x', out o int) returns setof int language plpgsql immutable strict as \$\$ begin end \$\$") as CreateFunction
        assertEquals(QName(null, "f"), c.name); assertEquals(true, c.replace); assertEquals(true, c.returnsSet); assertEquals("plpgsql", c.language); assertEquals(true, c.strict); assertEquals("immutable", c.volatility)
        assertEquals(listOf("IN", "IN", "OUT"), c.params.map { it.mode }); assertEquals("a", c.params[0].name); assertEquals(true, c.params[1].default != null)
        assertEquals(" begin end ", c.body)
        val d = one("drop function if exists s.f(int, text), g") as DropFunction
        assertEquals(true, d.ifExists); assertEquals(2, d.targets.size); assertEquals(listOf(TypeRef("int4"), TypeRef("text")), d.targets[0].second); assertEquals(null, d.targets[1].second)
        assertEquals(Do("plpgsql", " begin null; end "), one("do language plpgsql \$\$ begin null; end \$\$"))
        assertEquals(Call(QName(null, "p"), listOf(Expr.Const(Kind.INTEGER, "1"))), one("call p(1)"))
    }

    @Test fun extensionsRolesAndMaterializedViews() {
        assertEquals(CreateExtension("pgcrypto", true), one("create extension if not exists pgcrypto"))
        assertEquals(DropExtension(listOf("a", "b"), true, true), one("drop extension if exists a, b cascade"))
        val m = one("create materialized view mv (a) as select 1 with no data") as CreateTableAs
        assertEquals(true, m.materialized); assertEquals(false, m.withData); assertEquals(listOf("a"), m.columnNames)
        assertEquals(RefreshMatView(QName(null, "mv"), true, true), one("refresh materialized view concurrently mv"))
        assertEquals(DropView(listOf(QName(null, "mv")), false, false, materialized = true), one("drop materialized view mv"))
        assertEquals(CreateRole("r"), one("create role r"))
        assertEquals(Grant(true, "TABLE", false, listOf(GrantObject(QName(null, "t"))), listOf(PrivSpec("select", null)), listOf("r"), false, false, null), one("grant select on t to r"))
        assertEquals(GrantRole(true, listOf("g"), listOf("r"), null, false, true, false, null), one("grant g to r with inherit false, set true"))
        assertEquals(SetConstraints(null, true), one("set constraints all deferred"))
        val c = one("create table t (a int unique deferrable initially deferred, b int references p(id) deferrable)") as CreateTable
        assertEquals(true, c.columns[0].keyDeferrable); assertEquals(true, c.columns[0].keyInitiallyDeferred)
        assertEquals(true, c.columns[1].references!!.deferrable); assertEquals(false, c.columns[1].references!!.initiallyDeferred)
    }

    @Test fun domains() {
        val c = one("create domain d as int not null default 3 check (value > 0) constraint small check (value < 9)") as CreateDomain
        assertEquals(true, c.notNull); assertEquals(2, c.checks.size); assertEquals("small", c.checks[1].name); assertEquals(null, c.checks[0].name)
        assertEquals(AlterDomain(QName(null, "d"), DomainAction.SetNotNull), one("alter domain d set not null"))
        assertEquals(AlterDomain(QName(null, "d"), DomainAction.DropConstraint("small", true)), one("alter domain d drop constraint if exists small"))
        assertEquals(DropType(listOf(QName(null, "d")), true, true, domain = true), one("drop domain if exists d cascade"))
    }

    @Test fun copy() {
        val c = one("copy t (a, b) from stdin with (format csv, header true, delimiter ';', null 'NA')") as Copy
        assertEquals(true, c.from); assertEquals("STDIN", c.target); assertEquals(listOf("a", "b"), c.columns); assertEquals(true, c.options.csv); assertEquals(";", c.options.delimiter); assertEquals("NA", c.options.nullString); assertEquals("true", c.options.header)
        val o = one("copy (select 1) to stdout") as Copy
        assertEquals(false, o.from); assertEquals("STDOUT", o.target); assertEquals(true, o.query != null)
        assertEquals("FILE", (one("copy t to '/tmp/x'") as Copy).target)
        assertEquals("PROGRAM", (one("copy t from program 'cat'") as Copy).target)
    }

    @Test fun partitions() {
        val p = one("create table p (a int, b date) partition by range (a, b)") as CreateTable
        assertEquals(PartitionSpec("RANGE", listOf("a", "b")), p.partitionBy)
        val c = one("create table c partition of p for values from (1, minvalue) to (10, maxvalue)") as CreateTable
        assertEquals(QName(null, "p"), c.partitionOf); assertEquals("RANGE", c.bound!!.strategy); assertEquals(2, c.bound!!.lower.size)
        assertEquals(true, (one("create table d partition of p default") as CreateTable).bound!!.default)
        assertEquals(listOf(4, 1), (one("create table h partition of p for values with (modulus 4, remainder 1)") as CreateTable).bound!!.let { listOf(it.modulus, it.remainder) })
        assertEquals(AlterCommand.DetachPartition(QName(null, "c")), (one("alter table p detach partition c") as AlterTable).commands.single())
        assertEquals(true, (one("alter table p attach partition c for values in (1, 2)") as AlterTable).commands.single() is AlterCommand.AttachPartition)
    }

    @Test fun cursors() {
        val d = one("declare c scroll cursor with hold for select 1") as DeclareCursor
        assertEquals("c", d.name); assertEquals(true, d.scroll); assertEquals(true, d.hold)
        assertEquals(false, (one("declare c no scroll cursor for select 1") as DeclareCursor).scroll)
        assertEquals(Fetch("c", "FORWARD", 1, false), one("fetch next from c"))
        assertEquals(Fetch("c", "BACKWARD", 1, false), one("fetch prior from c"))
        assertEquals(Fetch("c", "ABSOLUTE", -1, false), one("fetch last from c"))
        assertEquals(Fetch("c", "FORWARD", null, false), one("fetch all from c"))
        assertEquals(Fetch("c", "ABSOLUTE", 0, false), one("fetch absolute 0 from c"))
        assertEquals(Fetch("c", "FORWARD", 3, true), one("move forward 3 from c"))
        assertEquals(ClosePortal(null), one("close all"))
        assertEquals(ClosePortal("c"), one("close c"))
    }

    @Test fun viewCheckOption() {
        assertEquals("CASCADED", (one("create view v as select 1 with cascaded check option") as CreateView).checkOption)
        assertEquals("LOCAL", (one("create view v as select 1 with local check option") as CreateView).checkOption)
        assertEquals(null, (one("create view v as select 1") as CreateView).checkOption)
    }

    @Test fun schemasAndIdentity() {
        assertEquals(CreateSchema("s", true, null), one("create schema if not exists s"))
        assertEquals(DropSchema(listOf("a", "b"), true, true), one("drop schema if exists a, b cascade"))
        assertEquals(SetSchema("TABLE", QName(null, "t"), "s", false), one("alter table t set schema s"))
        val a = (one("alter table t alter column id add generated always as identity (start with 5)") as AlterTable).commands.single() as AlterCommand.AddIdentity
        assertEquals(IdentityKind.ALWAYS, a.kind); assertEquals(5L, a.options.start)
        assertEquals(AlterCommand.DropIdentity("id", true), (one("alter table t alter column id drop identity if exists") as AlterTable).commands.single())
        assertEquals(AlterCommand.SetIdentity("id", IdentityKind.BY_DEFAULT), (one("alter table t alter column id set generated by default") as AlterTable).commands.single())
    }

    @Test fun setOperations() {
        val s = one("select a from t union all select b from u order by 1 limit 3") as Select
        assertEquals(SetOperator.UNION, s.setOp!!.op); assertTrue(s.setOp!!.all); assertEquals(1, s.orderBy.size); assertEquals(Expr.Const(Kind.INTEGER, "3"), s.limit)
        assertEquals(SetOperator.EXCEPT, (one("select 1 except select 2") as Select).setOp!!.op)
    }

    @Test fun syntaxErrorsStayParseFailures() {
        assertInstanceOf(ParseOutcome.Failure::class.java, AstBuilder.parse("selec 1"))
    }

    /** How much of the captured corpus the first-slice builder converts: printed, and a floor is asserted so regressions show. */
    @Test fun corpusCoverage() {
        val statements = Statements.all.filter { it.valid }
        var ok = 0; val unsupported = sortedMapOf<String, Int>(); var failures = 0
        for (s in statements) {
            when (val r = try { AstBuilder.parse(s.sql) } catch (e: UnsupportedSyntax) { unsupported.merge(e.feature, 1, Int::plus); continue }) {
                is ParseOutcome.Ok -> ok++
                is ParseOutcome.Failure -> failures++
            }
        }
        println("AST corpus: ${statements.size} statements, converted=$ok, syntax errors=$failures, unsupported=${unsupported.values.sum()} ${unsupported.entries.sortedByDescending { it.value }.take(12)}")
        assertTrue(ok >= 60, "converted only $ok")
    }
}
