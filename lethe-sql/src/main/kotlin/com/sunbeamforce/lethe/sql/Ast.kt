// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.sql

/** Lethe's own typed syntax tree (ADR 0014). Built from libpg_query's JSON by [AstBuilder]; carries no JSON and no parser types. */
internal data class QName(val schema: String?, val name: String) { override fun toString() = if (schema == null) name else "$schema.$name" }

/** A type as written: lower-case name without the `pg_catalog` prefix, optional modifiers (`varchar(20)` is [mods] = [20]) and array flag. */
internal data class TypeRef(val name: String, val mods: List<Int> = emptyList(), val isArray: Boolean = false)

internal sealed interface Expr {
    /** A literal. [kind] says how the text was written, as Postgres's grammar sees it. */
    data class Const(val kind: Kind, val text: String?) : Expr { enum class Kind { INTEGER, NUMERIC, STRING, BOOLEAN, NULL, BITSTRING } }
    data class Param(val number: Int) : Expr
    /** `name => value` (or `name := value`) in a function call. */
    data class NamedArg(val name: String, val value: Expr) : Expr
    data class ColumnRef(val qualifier: String?, val name: String) : Expr
    data class Binary(val op: String, val left: Expr, val right: Expr) : Expr
    data class Unary(val op: String, val arg: Expr) : Expr
    data class And(val args: List<Expr>) : Expr
    data class Or(val args: List<Expr>) : Expr
    data class Not(val arg: Expr) : Expr
    data class IsNull(val arg: Expr, val negated: Boolean) : Expr
    data class In(val arg: Expr, val values: List<Expr>, val negated: Boolean) : Expr
    data class Like(val arg: Expr, val pattern: Expr, val caseInsensitive: Boolean, val negated: Boolean) : Expr
    data class Cast(val arg: Expr, val type: TypeRef) : Expr
    data class Call(val name: QName, val args: List<Expr>, val star: Boolean = false, val distinct: Boolean = false, val over: WindowSpec? = null,
        /** `agg(...) FILTER (WHERE ...)` */ val filter: Expr? = null, /** `agg(... ORDER BY ...)` */ val aggOrder: List<OrderBy> = emptyList(),
        /** `agg(args) WITHIN GROUP (ORDER BY ...)`: an ordered-set aggregate; [aggOrder] is the ordering of the group. */ val withinGroup: Boolean = false,
        /** `f(VARIADIC array)`: the last argument is the whole array for a variadic parameter. */ val variadic: Boolean = false) : Expr
    /** `PARTITION BY ... ORDER BY ...` of a window function call (the default frame only). */
    /** `OVER (...)`: partition, order, and the frame ([frame] null is the default, `RANGE BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW`). */
    data class WindowSpec(val partitionBy: List<Expr>, val orderBy: List<OrderBy>, val frame: Frame? = null)
    enum class FrameMode { ROWS, RANGE, GROUPS }
    enum class FrameExclude { NO_OTHERS, CURRENT_ROW, GROUP, TIES }
    data class FrameBound(val kind: Kind, val offset: Expr? = null) { enum class Kind { UNBOUNDED_PRECEDING, PRECEDING, CURRENT_ROW, FOLLOWING, UNBOUNDED_FOLLOWING } }
    data class Frame(val mode: FrameMode, val start: FrameBound, val end: FrameBound, val exclude: FrameExclude)
    /** `ARRAY[a, b, ...]`. */
    data class ArrayLiteral(val elements: List<Expr>) : Expr
    /** `left op ANY (array)` or `left op ALL (array)`. */
    data class AnyAll(val op: String, val left: Expr, val array: Expr, val all: Boolean) : Expr
    data class Coalesce(val args: List<Expr>) : Expr
    /** `CASE [arg] WHEN ... THEN ... [ELSE ...] END`. With [arg] each `when` is compared to it for equality; without, each is a boolean condition. */
    data class Case(val arg: Expr?, val whens: List<Pair<Expr, Expr>>, val default: Expr?) : Expr
    /** A subquery used as an expression. For [Kind.ANY]/[Kind.ALL], [test] is compared with each row using [op]. */
    data class SubQuery(val kind: Kind, val query: Statement.Select, val test: Expr? = null, val op: String? = null) : Expr { enum class Kind { SCALAR, EXISTS, ANY, ALL, ARRAY } }
    /** `a IS [NOT] DISTINCT FROM b`: equality that treats NULL as a value. */
    data class Distinct(val left: Expr, val right: Expr, val negated: Boolean) : Expr
    /** `a IS [NOT] TRUE|FALSE|UNKNOWN`. */
    data class BoolTest(val arg: Expr, val value: Boolean?, val negated: Boolean) : Expr
    /** `array[index]` (one-based; a single subscript only). */
    /** `arg[i]`, `arg[a:b]`, `arg[i][j]`: each [Sub] is one bracket pair. */
    data class Subscript(val arg: Expr, val subs: List<Sub>) : Expr { data class Sub(val lower: Expr?, val upper: Expr?, val slice: Boolean) }
    /** `(record).field`. */
    data class FieldSelect(val arg: Expr, val field: String) : Expr
    /** `ROW(a, b)` or `(a, b)`. */
    data class RowCtor(val args: List<Expr>, val explicit: Boolean) : Expr
    /** `t` or `t.*` used as a value: the whole row of a FROM item. */
    data class WholeRow(val qualifier: String) : Expr
    /** `ROLLUP (...)`, `CUBE (...)`, `GROUPING SETS (...)` (kind SETS) or `()` (kind EMPTY) in GROUP BY. */
    data class GroupingSets(val kind: String, val content: List<Expr>) : Expr
    /** `GROUPING(a, b)`: a bit mask of which arguments the current grouping set left out. */
    data class GroupingFn(val args: List<Expr>) : Expr
    /** `expr COLLATE name`. */
    data class Collate(val arg: Expr, val collation: String) : Expr
    /** `(expr).*` in a select list: every field of a composite value. */
    data class FieldStar(val arg: Expr) : Expr
    /** The `DEFAULT` keyword in an INSERT values list or UPDATE assignment. */
    data object Default : Expr
}

/** One item of a select list or RETURNING list: `*`, `t.*`, or an expression with an optional alias. */
internal sealed interface SelectItem {
    data class Star(val qualifier: String?) : SelectItem
    data class Item(val expr: Expr, val alias: String?) : SelectItem
}

internal data class OrderBy(val expr: Expr, val descending: Boolean, val nullsFirst: Boolean?)

/** `TABLESAMPLE method (percent) [REPEATABLE (seed)]`. */
internal data class TableSample(val method: String, val percent: Expr, val repeatable: Expr?)
/** [only]: written `ONLY name`, so the rows of tables that inherit from it are left out. */
internal data class TableRef(val name: QName, val alias: String?, val sample: TableSample? = null, val only: Boolean = false) : FromItem

/** A table function in FROM, e.g. `generate_series(1, 5) AS g(n)`. */
internal data class FunctionRef(val call: Expr.Call, val alias: String?, val columnAliases: List<String>, val lateral: Boolean = false,
    /** `WITH ORDINALITY`: a numbering column is added. */ val ordinality: Boolean = false,
    /** `ROWS FROM (f(), g())`: all the calls (the first is also [call]); empty for a single plain call. */ val rowsFrom: List<Expr.Call> = emptyList(),
    /** `AS alias(column type, ...)`: the columns of a function that returns `record`. */ val columnDefs: List<Pair<String, TypeRef>> = emptyList()) : FromItem

internal enum class LockStrength { UPDATE, NO_KEY_UPDATE, SHARE, KEY_SHARE }
internal enum class LockWait { WAIT, NOWAIT, SKIP_LOCKED }
/** `FOR UPDATE|NO KEY UPDATE|SHARE|KEY SHARE [OF tables] [NOWAIT | SKIP LOCKED]`; an empty [of] means every table of the FROM clause. */
internal data class LockClause(val strength: LockStrength, val of: List<String>, val wait: LockWait)

internal enum class SetOperator { UNION, INTERSECT, EXCEPT }
internal data class SetOp(val op: SetOperator, val all: Boolean, val left: Statement.Select, val right: Statement.Select)

/** A subquery in FROM, with an optional alias and column renames. */
internal data class SubSelect(val query: Statement.Select, val alias: String?, val columnAliases: List<String>, val lateral: Boolean = false) : FromItem

/** One column of `XMLTABLE`: `name type PATH expr [DEFAULT expr] [NOT NULL]`, or `name FOR ORDINALITY`; a column without PATH reads the child named like itself. */
internal data class XmlTableColumn(val name: String, val type: TypeRef?, val ordinality: Boolean, val path: Expr?, val default: Expr?, val notNull: Boolean)

/** `JSON_TABLE(context, path [PASSING ...] COLUMNS (...) [ON ERROR ...])` in FROM. [onError] is `E` (ERROR) or `A` (EMPTY, the default). */
internal data class JsonTableRef(val context: Expr, val path: Expr, val passing: List<Pair<String, Expr>>, val columns: List<JsonTableColumn>, val onError: Char, val alias: String?, val columnAliases: List<String>) : FromItem
internal sealed interface JsonTableColumn {
    data class Ordinality(val name: String) : JsonTableColumn
    /** A column read from the row item: [kind] V (JSON_VALUE), Q (JSON_QUERY, FORMAT JSON) or E (EXISTS); behaviours as in the `lethe_jf_` function names. */
    data class Value(val name: String, val type: TypeRef, val path: Expr?, val kind: Char, val onEmpty: Char, val onError: Char, val emptyDefault: Expr?, val errorDefault: Expr?, val wrapper: Char, val quotes: Char) : JsonTableColumn
    data class Nested(val path: Expr, val columns: List<JsonTableColumn>) : JsonTableColumn
}
/** `XMLTABLE([XMLNAMESPACES(...),] row PASSING doc COLUMNS ...)` in FROM; a prefix of null stands for `DEFAULT 'uri'`. It may read the FROM items before it, as LATERAL does. */
internal data class XmlTableRef(val row: Expr, val doc: Expr, val namespaces: List<Pair<String?, Expr>>, val columns: List<XmlTableColumn>, val alias: String?, val columnAliases: List<String>) : FromItem

internal sealed interface FromItem
internal enum class JoinType { INNER, LEFT, RIGHT, FULL, CROSS }
/** `left JOIN right ON on` or `USING (columns)`; [on] and [using] are both empty/null for CROSS and NATURAL-less forms. */
internal data class Join(val type: JoinType, val left: FromItem, val right: FromItem, val on: Expr?, val using: List<String>) : FromItem

internal sealed interface Statement {
    data class Select(
        val items: List<SelectItem>, val from: List<FromItem>, val where: Expr?, val orderBy: List<OrderBy>, val limit: Expr?, val offset: Expr?,
        val distinct: Boolean = false, val groupBy: List<Expr> = emptyList(), val having: Expr? = null,
        /** Set when this SELECT is `left UNION|INTERSECT|EXCEPT [ALL] right`; [items]/[from] are then empty and [orderBy]/[limit]/[offset] apply to the combination. */
        val setOp: SetOp? = null,
        val locking: List<LockClause> = emptyList(),
        /** Set for a bare `VALUES (...), (...)`: [items] and [from] are then empty. */
        val values: List<List<Expr>>? = null,
        /** `WITH [RECURSIVE] name [(columns)] AS (query), ...` in front of this SELECT. */
        val with: List<Cte> = emptyList(), val withRecursive: Boolean = false,
        /** `SELECT DISTINCT ON (exprs)`: the first row (in ORDER BY order) for each distinct value of these. */
        val distinctOn: List<Expr> = emptyList(),
        /** `FETCH FIRST n ROWS WITH TIES`: [limit] rows, plus every following row that ties with the last one on the ORDER BY keys. */
        val withTies: Boolean = false,
    ) : Statement

    /** One common table expression: a named query the rest of the statement can read like a table. */
    data class Cte(val name: String, val columnNames: List<String>, val query: Select, val modifying: Statement? = null)

    enum class IdentityKind { ALWAYS, BY_DEFAULT }
    data class SequenceOptions(val start: Long? = null, val increment: Long? = null, val min: Long? = null, val max: Long? = null, val cycle: Boolean = false,
        /** True when CYCLE or NO CYCLE was written (ALTER SEQUENCE changes only what was written). */ val cycleGiven: Boolean = false,
        /** OWNED BY: table and column names (`[schema.]table.column`), an empty list for `OWNED BY NONE`, null when not written. */ val ownedBy: List<String>? = null,
        /** CACHE n. */ val cache: Long? = null, /** AS smallint, integer or bigint (normalised), null when not written. */ val dataType: String? = null)
    data class Identity(val kind: IdentityKind, val options: SequenceOptions)
    data class ColumnDef(val name: String, val type: TypeRef, val notNull: Boolean, val default: Expr?, val primaryKey: Boolean, val unique: Boolean,
                         val identity: Identity? = null, val references: TableConstraint.ForeignKey? = null, val check: Expr? = null, val generated: Expr? = null,
                         /** DEFERRABLE / INITIALLY DEFERRED written after this column's PRIMARY KEY or UNIQUE. */ val keyDeferrable: Boolean = false, val keyInitiallyDeferred: Boolean = false,
                         /** The names written with `CONSTRAINT name` before this column's PRIMARY KEY, UNIQUE and CHECK. */ val pkName: String? = null, val uniqueName: String? = null, val checkName: String? = null,
                         /** `COLLATE name` written on the column. */ val collation: String? = null,
                         /** `CONSTRAINT name NOT NULL` written on the column (PostgreSQL 18 keeps the name). */ val notNullName: String? = null)
    enum class FkAction { NO_ACTION, RESTRICT, CASCADE, SET_NULL, SET_DEFAULT }
    data class ExclusionElem(val expr: Expr, val op: String)

    sealed interface TableConstraint {
        data class PrimaryKey(val columns: List<String>, val name: String?, val deferrable: Boolean = false, val initiallyDeferred: Boolean = false, /** `USING INDEX name` */ val usingIndex: String? = null) : TableConstraint
        data class Unique(val columns: List<String>, val name: String?, val deferrable: Boolean = false, val initiallyDeferred: Boolean = false, /** `USING INDEX name` */ val usingIndex: String? = null) : TableConstraint
        data class ForeignKey(val columns: List<String>, val refTable: QName, val refColumns: List<String>, val onDelete: FkAction, val onUpdate: FkAction, val name: String?, val deferrable: Boolean = false, val initiallyDeferred: Boolean = false) : TableConstraint
        data class Check(val expr: Expr, val name: String?) : TableConstraint
        /** `[CONSTRAINT name] NOT NULL column` as a table constraint (PostgreSQL 18). */
        data class NotNull(val column: String, val name: String?) : TableConstraint
        /** `EXCLUDE USING method (element WITH operator, ...) [WHERE (...)]`. */
        data class Exclusion(val elements: List<ExclusionElem>, val method: String, val where: Expr?, val name: String?, val deferrable: Boolean = false, val initiallyDeferred: Boolean = false) : TableConstraint
    }
    /** `PARTITION BY RANGE|LIST|HASH (columns)`. */
    data class PartitionSpec(val strategy: String, val columns: List<String>)
    /** `FOR VALUES FROM (...) TO (...)`, `IN (...)`, `WITH (MODULUS m, REMAINDER r)` or `DEFAULT`; `MINVALUE`/`MAXVALUE` arrive as `ColumnRef`s of those names. */
    data class PartitionBoundSpec(val strategy: String?, val default: Boolean, val lower: List<Expr>, val upper: List<Expr>, val values: List<Expr>, val modulus: Int?, val remainder: Int?)
    data class CreateTable(val name: QName, val columns: List<ColumnDef>, val constraints: List<TableConstraint>, val ifNotExists: Boolean,
        val partitionBy: PartitionSpec? = null, /** `PARTITION OF parent` */ val partitionOf: QName? = null, val bound: PartitionBoundSpec? = null,
        /** `p` permanent, `u` unlogged, `t` temporary. */ val persistence: Char = 'p', /** ON COMMIT of a temporary table: PRESERVE, DELETE or DROP; null when not written. */ val onCommit: String? = null,
        /** `LIKE source ...` elements; their columns go before column number `at` of [columns]. */ val likes: List<TableLike> = emptyList(),
        /** `INHERITS (parent, ...)`. */ val inherits: List<QName> = emptyList(),
        /** `CREATE FOREIGN TABLE ... SERVER s`: the server, the table's options and the options of each column. */
        val foreignServer: String? = null, val foreignOptions: List<ForeignOption> = emptyList(),
        val columnOptions: Map<String, List<ForeignOption>> = emptyMap()) : Statement
    /** `LIKE table [INCLUDING|EXCLUDING ...]` in CREATE TABLE; [options] is the server's bit mask of the INCLUDING choices. */
    data class TableLike(val table: QName, val options: Int, val at: Int)
    /** `CREATE POLICY`: [command] is ALL, SELECT, INSERT, UPDATE or DELETE; [roles] holds names, `$public`, `$current_user` or `$session_user`. */
    data class CreatePolicy(val name: String, val table: QName, val command: String, val permissive: Boolean, val roles: List<String>, val using: Expr?, val withCheck: Expr?) : Statement
    /** `ALTER POLICY`: what is null stays as it was. */
    data class AlterPolicy(val name: String, val table: QName, val roles: List<String>?, val using: Expr?, val withCheck: Expr?) : Statement
    data class DropPolicy(val name: String, val table: QName, val ifExists: Boolean) : Statement
    data class RenamePolicy(val table: QName, val name: String, val to: String) : Statement
    data class DropTable(val names: List<QName>, val ifExists: Boolean, val cascade: Boolean = false, val foreign: Boolean = false) : Statement
    data class CreateSequence(val name: QName, val options: SequenceOptions, val ifNotExists: Boolean, val persistence: Char = 'p') : Statement
    /** `ALTER SEQUENCE name RESTART [WITH n]`; the only form supported. */
    /** `ALTER SEQUENCE|INDEX name RENAME TO new`. */
    /** `ALTER TABLE|VIEW|MATERIALIZED VIEW name RENAME TO new`: [kind] is TABLE, VIEW or MATERIALIZED VIEW, and ALTER TABLE also renames views and sequences, as the server allows. */
    data class RenameAny(val kind: String, val name: QName, val to: String, val ifExists: Boolean) : Statement
    data class RenameRelation(val sequence: Boolean, val name: QName, val to: String, val ifExists: Boolean) : Statement
    data class CreateDatabase(val name: String, val template: String?) : Statement
    data class DropDatabase(val name: String, val ifExists: Boolean, val force: Boolean) : Statement
    data class AlterSequence(val name: QName, val restart: Boolean, val restartWith: Long?, val options: SequenceOptions, val ifExists: Boolean) : Statement
    data class DropSequence(val names: List<QName>, val ifExists: Boolean, val cascade: Boolean = false) : Statement
    /** One index key: a column name or an expression. */
    data class IndexKey(val column: String?, val expr: Expr?)
    data class CreateIndex(val name: String?, val table: QName, val keys: List<IndexKey>, val unique: Boolean, val ifNotExists: Boolean, val where: Expr? = null) : Statement
    data class DropIndex(val names: List<QName>, val ifExists: Boolean) : Statement
    data class Truncate(
        val tables: List<QName>,
        val restartIdentity: Boolean,
        val cascade: Boolean,
        /** The positions in [tables] of the names written `ONLY name`. */
        val only: Set<Int> = emptySet(),
    ) : Statement

    sealed interface AlterCommand {
        data class AddColumn(val column: ColumnDef, val ifNotExists: Boolean) : AlterCommand
        data class DropColumn(val name: String, val ifExists: Boolean, val cascade: Boolean = false) : AlterCommand
        data class AddConstraint(val constraint: TableConstraint) : AlterCommand
        data class DropConstraint(val name: String, val ifExists: Boolean) : AlterCommand
        data class SetNotNull(val column: String) : AlterCommand
        data class DropNotNull(val column: String) : AlterCommand
        data class SetDefault(val column: String, val default: Expr?) : AlterCommand
        data class RenameColumn(val from: String, val to: String) : AlterCommand
        data class RenameTable(val to: String) : AlterCommand
        data class RenameConstraint(val from: String, val to: String) : AlterCommand
        /** `ALTER COLUMN c ADD GENERATED ALWAYS|BY DEFAULT AS IDENTITY`, `SET GENERATED ...` (only the kind changes) and `DROP IDENTITY [IF EXISTS]`. */
        data class AddIdentity(val column: String, val kind: IdentityKind, val options: SequenceOptions) : AlterCommand
        data class SetIdentity(val column: String, val kind: IdentityKind?, val options: SequenceOptions = SequenceOptions(), val restart: Boolean = false, val restartWith: Long? = null) : AlterCommand
        data class DropIdentity(val column: String, val ifExists: Boolean) : AlterCommand
        data class AttachPartition(val table: QName, val bound: PartitionBoundSpec) : AlterCommand
        data class DetachPartition(val table: QName) : AlterCommand
        /** `ENABLE|DISABLE TRIGGER name | ALL | USER`; [name] is null for ALL and USER. */
        data class TriggerState(val name: String?, val enabled: Boolean) : AlterCommand
        /** Storage and statistics options (`SET STORAGE`, `SET STATISTICS`, `SET (fillfactor = ...)`): accepted, they change nothing observable here. */
        data class Ignored(val what: String) : AlterCommand
        /** `CLUSTER ON index`: nothing is stored differently, but the index has to exist. */
        data class ClusterOn(val index: String) : AlterCommand
        /** REPLICA IDENTITY: [kind] is the server's letter (d default, f full, n nothing, i index) and [index] the index of `i`. */
        data class ReplicaIdentity(val kind: Char, val index: String?) : AlterCommand
        /** `SET LOGGED` (true) or `SET UNLOGGED` (false). */
        data class SetLogged(val logged: Boolean) : AlterCommand
        /** `ENABLE | DISABLE | FORCE | NO FORCE ROW LEVEL SECURITY`: [kind] is ENABLE, DISABLE, FORCE or NO_FORCE. */
        data class RowSecurity(val kind: String) : AlterCommand
        data class AlterType(val column: String, val type: TypeRef, val using: Expr?, val collation: String? = null) : AlterCommand
        /** `INHERIT parent` and `NO INHERIT parent`. */
        data class Inherit(val parent: QName) : AlterCommand
        /** `ALTER FOREIGN TABLE t OPTIONS (...)` and `ALTER COLUMN c OPTIONS (...)`. */
        data class ForeignOptions(val options: List<ForeignOption>) : AlterCommand
        data class ColumnForeignOptions(val column: String, val options: List<ForeignOption>) : AlterCommand
        data class NoInherit(val parent: QName) : AlterCommand
    }
    /** [only]: written `ALTER TABLE ONLY name`, so the tables that inherit from it are left alone. */
    data class AlterTable(
        val table: QName,
        val commands: List<AlterCommand>,
        val ifExists: Boolean,
        val only: Boolean = false,
        /** Written `ALTER FOREIGN TABLE`. */ val foreign: Boolean = false,
    ) : Statement

    /** `SET col = value`, or `SET col.field[2] = value` where [path] names the part of the column to change. */
    data class Assignment(val column: String, val value: Expr, val path: List<PathStep> = emptyList())
    sealed interface PathStep { data class Field(val name: String) : PathStep; data class Index(val index: Expr) : PathStep }
    /** `ON CONFLICT [(target)] DO NOTHING | DO UPDATE SET ... [WHERE ...]`. A null [target] matches any unique constraint. */
    data class OnConflict(val target: List<String>?, val doNothing: Boolean, val set: List<Assignment>, val where: Expr?)
    data class Insert(val table: QName, val columns: List<String>?, val rows: List<List<Expr>>?, val query: Select?, val returning: List<SelectItem>, val onConflict: OnConflict? = null, val with: List<Cte> = emptyList(), val withRecursive: Boolean = false, val returningNames: Pair<String?, String?>? = null) : Statement
    data class Update(val table: TableRef, val set: List<Assignment>, val where: Expr?, val returning: List<SelectItem>, val from: List<FromItem> = emptyList(), val with: List<Cte> = emptyList(), val withRecursive: Boolean = false, val returningNames: Pair<String?, String?>? = null) : Statement
    /** `EXPLAIN [(options)] statement`: [options] by lower-case name (`analyze`, `verbose`, `costs`, `buffers`, `timing`, `summary`, `format`) with their written value, `true` when none was given. */
    data class Explain(val query: Statement, val options: Map<String, String>) : Statement
    /** One `WHEN [NOT] MATCHED [AND condition] THEN ...` clause of a `MERGE`; [kind] is UPDATE, DELETE, INSERT or NOTHING. */
    data class MergeClause(val matched: Boolean, val condition: Expr?, val kind: String, val set: List<Assignment> = emptyList(), val columns: List<String>? = null, val values: List<Expr>? = null, val overriding: String? = null)
    data class Merge(val table: TableRef, val source: FromItem, val on: Expr, val clauses: List<MergeClause>, val with: List<Cte> = emptyList(), val withRecursive: Boolean = false, val returning: List<SelectItem> = emptyList(), val returningNames: Pair<String?, String?>? = null) : Statement
    data class Delete(val table: TableRef, val where: Expr?, val returning: List<SelectItem>, val using: List<FromItem> = emptyList(), val with: List<Cte> = emptyList(), val withRecursive: Boolean = false, val returningNames: Pair<String?, String?>? = null) : Statement

    data class Transaction(val kind: Kind, val savepoint: String? = null, val isolation: String? = null, val readOnly: Boolean? = null, val deferrable: Boolean? = null) : Statement { /** [savepoint] holds the identifier of PREPARE TRANSACTION, COMMIT PREPARED and ROLLBACK PREPARED. */ enum class Kind { BEGIN, COMMIT, ROLLBACK, SAVEPOINT, RELEASE, ROLLBACK_TO, PREPARE, COMMIT_PREPARED, ROLLBACK_PREPARED } }
    /** `CREATE TEXT SEARCH CONFIGURATION name (COPY = other | PARSER = default)`: [options] are lower-cased names with their values as qualified names. */
    data class CreateTsConfig(val name: QName, val options: Map<String, String>) : Statement
    data class DropTsConfig(val names: List<QName>, val ifExists: Boolean, val cascade: Boolean) : Statement
    /** `ALTER TEXT SEARCH CONFIGURATION ... RENAME TO | OWNER TO | SET SCHEMA`: [action] is RENAME, OWNER or SCHEMA. */
    data class AlterTsConfig(val name: QName, val action: String, val argument: String, val ifExists: Boolean) : Statement
    /** `CREATE CAST (source AS target) WITH FUNCTION f(args) | WITHOUT FUNCTION | WITH INOUT [AS IMPLICIT | AS ASSIGNMENT]`: [context] is `e`, `a` or `i`; [method] is `f` (function), `b` (without function) or `i` (inout). */
    data class CreateCast(val source: TypeRef, val target: TypeRef, val function: QName?, val functionArgs: List<TypeRef>?, val method: Char, val context: Char) : Statement
    data class DropCast(val source: TypeRef, val target: TypeRef, val ifExists: Boolean) : Statement
    /** An operator as `DROP OPERATOR` and `ALTER OPERATOR` name it: [left] or [right] is null for a prefix or postfix operator (`NONE`). */
    data class OperatorRef(val name: QName, val left: TypeRef?, val right: TypeRef?)
    /** `CREATE OPERATOR name (leftarg = ..., rightarg = ..., function = ..., ...)`; [options] are lower-cased names with their values as text (`true` for a bare flag). */
    data class CreateOperator(val name: QName, val options: Map<String, String>) : Statement
    data class DropOperator(val targets: List<OperatorRef>, val ifExists: Boolean, val cascade: Boolean) : Statement
    /** `ALTER OPERATOR ... OWNER TO | SET SCHEMA`: [action] is OWNER or SCHEMA. */
    data class AlterOperator(val target: OperatorRef, val action: String, val argument: String) : Statement
    /** `CREATE COLLATION [IF NOT EXISTS] name (option = value, ...)` or `... FROM existing` ([from]); [options] are lower-cased names with their values as text. */
    data class CreateCollation(val name: QName, val options: Map<String, String>, val from: QName?, val ifNotExists: Boolean) : Statement
    data class DropCollation(val names: List<QName>, val ifExists: Boolean, val cascade: Boolean) : Statement

    /**
     * One entry of an `OPTIONS (...)` list. [action] is ADD, SET or DROP in an ALTER and null in a CREATE; [value] is
     * null for DROP.
     */
    data class ForeignOption(val name: String, val value: String?, val action: String?)

    /** `HANDLER f`, `VALIDATOR f` or the `NO` forms: [given] is false when the clause was not written, [name] null for `NO ...`. */
    data class FdwFunction(val given: Boolean, val name: QName?)

    data class CreateForeignDataWrapper(
        val name: String,
        val handler: FdwFunction,
        val validator: FdwFunction,
        val options: List<ForeignOption>,
    ) : Statement

    /** `ALTER FOREIGN DATA WRAPPER`: what is not written stays as it was; [options] may be empty. */
    data class AlterForeignDataWrapper(
        val name: String,
        val handler: FdwFunction,
        val validator: FdwFunction,
        val options: List<ForeignOption>,
    ) : Statement

    data class CreateForeignServer(
        val name: String,
        val type: String?,
        val version: String?,
        val wrapper: String,
        val ifNotExists: Boolean,
        val options: List<ForeignOption>,
    ) : Statement

    /** `ALTER SERVER`: [version] is the new version when [versionGiven] (null with it for `VERSION NULL`). */
    data class AlterForeignServer(
        val name: String,
        val versionGiven: Boolean,
        val version: String?,
        val options: List<ForeignOption>,
    ) : Statement

    /** `CREATE|ALTER USER MAPPING FOR user SERVER s`: [user] is a role name, `$public`, `$current_user` or `$session_user`. */
    data class CreateUserMapping(
        val user: String,
        val server: String,
        val ifNotExists: Boolean,
        val options: List<ForeignOption>,
    ) : Statement

    data class AlterUserMapping(val user: String, val server: String, val options: List<ForeignOption>) : Statement
    data class DropUserMapping(val user: String, val server: String, val ifExists: Boolean) : Statement

    /** One name of a publication: a table, the tables of a schema, or of the current schema ([kind] TABLE, SCHEMA, CURRENT_SCHEMA). */
    data class PublicationItem(
        val kind: String,
        val table: QName?,
        val schema: String?,
        /** False for `ONLY t`. */
        val descend: Boolean,
        /** The row filter (`WHERE (...)`) of a table. */
        val filter: Expr? = null,
        /** The column list of a table. */
        val columns: List<String>? = null,
    ) {
        val filtered: Boolean get() = filter != null || columns != null
    }

    /** A publication parameter: [value] is the text of its argument (null when it has none). */
    data class PublicationOption(val name: String, val value: String?)

    data class CreatePublication(
        val name: String,
        val allTables: Boolean,
        val items: List<PublicationItem>,
        val options: List<PublicationOption>,
    ) : Statement

    /** `ALTER PUBLICATION`: [action] is ADD, DROP, SET (of objects) or OPTIONS (`SET (...)`). */
    data class AlterPublication(
        val name: String,
        val action: String,
        val items: List<PublicationItem>,
        val options: List<PublicationOption>,
    ) : Statement

    data class DropPublication(val names: List<String>, val ifExists: Boolean, val cascade: Boolean) : Statement

    /** `DROP FOREIGN DATA WRAPPER` and `DROP SERVER`: [kind] is WRAPPER or SERVER. */
    data class DropForeign(val kind: String, val names: List<String>, val ifExists: Boolean, val cascade: Boolean) :
        Statement
    /** `ALTER COLLATION name RENAME TO | OWNER TO | SET SCHEMA | REFRESH VERSION`: [action] is RENAME, OWNER, SCHEMA or REFRESH. */
    data class AlterCollation(val name: QName, val action: String, val argument: String?, val ifExists: Boolean) : Statement
    /** One item of `CREATE STATISTICS`: a column name or an expression. */
    data class StatsItem(val column: String?, val expr: Expr?)
    /** `CREATE STATISTICS [IF NOT EXISTS] [name] [(kinds)] ON items FROM table`; [name] is null when the server picks one. */
    data class CreateStatistics(val name: QName?, val kinds: List<String>, val items: List<StatsItem>, val table: QName, val ifNotExists: Boolean) : Statement
    /** `ALTER STATISTICS name RENAME TO | OWNER TO | SET SCHEMA | SET STATISTICS`: [action] is RENAME, OWNER, SCHEMA or TARGET; [argument] the new name, owner or schema; [target] the new target. */
    data class AlterStatistics(val name: QName, val action: String, val argument: String?, val target: Int?, val ifExists: Boolean) : Statement
    data class DropStatistics(val names: List<QName>, val ifExists: Boolean, val cascade: Boolean) : Statement
    data class SetVariable(val name: String, val values: List<String>, val local: Boolean) : Statement
    data class ShowVariable(val name: String) : Statement
    /** `SET TRANSACTION ...` (this transaction) or, with [session], `SET SESSION CHARACTERISTICS AS TRANSACTION ...` (the defaults). [isolation] is the lower-case level text. */
    data class SetTransaction(val isolation: String?, val readOnly: Boolean?, val session: Boolean) : Statement
    /** `DISCARD ALL | PLANS | SEQUENCES | TEMP`; [what] is the upper-case word. */
    data class Discard(val what: String) : Statement
    /** `PREPARE name [(type, ...)] AS statement`. */
    data class Prepare(val name: String, val argTypes: List<TypeRef>, val query: Statement) : Statement
    /** `EXECUTE name [(argument, ...)]`. */
    data class ExecutePrepared(val name: String, val args: List<Expr>) : Statement
    /** `DEALLOCATE name`, or `DEALLOCATE ALL` when [name] is null. */
    data class Deallocate(val name: String?) : Statement
    /** `CREATE [OR REPLACE] VIEW name [(column names)] AS query` (without CHECK OPTION or TEMP). */
    data class CreateView(val name: QName, val columnNames: List<String>, val query: Select, val replace: Boolean, /** LOCAL or CASCADED for WITH [LOCAL|CASCADED] CHECK OPTION */ val checkOption: String? = null, val persistence: Char = 'p', val securityInvoker: Boolean = false) : Statement
    data class DropView(val names: List<QName>, val ifExists: Boolean, val cascade: Boolean, val materialized: Boolean = false) : Statement
    /** `CREATE [MATERIALIZED VIEW | TABLE] name [(columns)] AS query [WITH [NO] DATA]`. */
    data class CreateTableAs(val name: QName, val columnNames: List<String>, val query: Select, val ifNotExists: Boolean, val materialized: Boolean, val withData: Boolean,
        /** `p`, `u` or `t`, as on CreateTable. */ val persistence: Char = 'p', /** Written as `SELECT ... INTO`, which names itself in a read-only error. */ val selectInto: Boolean = false, val onCommit: String? = null) : Statement
    data class RefreshMatView(val name: QName, val concurrently: Boolean, val withData: Boolean) : Statement
    data class CreateSchema(val name: String, val ifNotExists: Boolean, val authorization: String?) : Statement
    data class DropSchema(val names: List<String>, val ifExists: Boolean, val cascade: Boolean) : Statement
    /** `ALTER TABLE|VIEW|SEQUENCE name SET SCHEMA newSchema`; [kind] is TABLE, VIEW or SEQUENCE. */
    data class SetSchema(val kind: String, val name: QName, val newSchema: String, val ifExists: Boolean) : Statement
    data class CreateExtension(val name: String, val ifNotExists: Boolean) : Statement
    data class DropExtension(val names: List<String>, val ifExists: Boolean, val cascade: Boolean) : Statement
    /** The attributes `CREATE ROLE` and `ALTER ROLE` can set; null is "not written". */
    data class RoleOptions(val superuser: Boolean? = null, val createDb: Boolean? = null, val createRole: Boolean? = null, val inherit: Boolean? = null, val login: Boolean? = null, val replication: Boolean? = null, val bypassRls: Boolean? = null,
        /** PASSWORD 'x' (the text) and whether a PASSWORD clause was written (PASSWORD NULL has no text). */ val password: String? = null, val passwordWritten: Boolean = false,
        val validUntil: String? = null, val connectionLimit: Int? = null, /** IN ROLE / IN GROUP */ val inRoles: List<String> = emptyList(), /** ROLE / USER */ val members: List<String> = emptyList(), /** ADMIN */ val admins: List<String> = emptyList())
    /** [kind] is ROLE, USER (LOGIN by default) or GROUP. */
    data class CreateRole(val name: String, val options: RoleOptions = RoleOptions(), val kind: String = "ROLE") : Statement
    /** [members] is 1 for ALTER GROUP ... ADD USER, -1 for DROP USER, 0 otherwise. */
    data class AlterRole(val name: String, val options: RoleOptions, val members: Int = 0) : Statement
    data class RenameSchema(val name: String, val to: String) : Statement
    data class RenameRole(val name: String, val to: String) : Statement
    data class DropRole(val names: List<String>, val ifExists: Boolean) : Statement
    /** A statement about roles and privileges that Lethe accepts without enforcing: ALTER ROLE, GRANT, REVOKE, ALTER DEFAULT PRIVILEGES. [roles] must exist; [tables] are the tables a GRANT names. */
    data class Privileges(val tag: String, val roles: List<String>, val tables: List<QName>) : Statement
    data class CreateEnum(val name: QName, val labels: List<String>) : Statement
    /** `CREATE TYPE name AS (field type, ...)`. */
    /** `CREATE TYPE name AS RANGE (subtype = ..., ...)`: [options] are the attribute names given. */
    data class CreateRange(val name: QName, val subtype: TypeRef?, val options: List<String>) : Statement
    data class CreateComposite(val name: QName, val fields: List<Pair<String, TypeRef>>) : Statement
    /** `ALTER TYPE name ADD VALUE [IF NOT EXISTS] 'label' [BEFORE | AFTER 'neighbor']`. */
    data class AlterEnum(val name: QName, val label: String, val neighbor: String?, val after: Boolean, val ifNotExists: Boolean, /** `RENAME VALUE old TO label`: the label being renamed. */ val renameFrom: String? = null) : Statement
    /** One privilege of a GRANT or REVOKE as written (`select`, `all`), with the columns it was limited to. */
    data class PrivSpec(val name: String, val columns: List<String>?)
    /** An object a GRANT or REVOKE names: a relation, schema, function (with its argument types when written), type or database. */
    data class GrantObject(val name: QName, val args: List<TypeRef>? = null)
    /**
     * `GRANT|REVOKE privileges ON objects TO|FROM grantees`. [kind] is TABLE, SEQUENCE, FUNCTION, PROCEDURE, ROUTINE, SCHEMA, DATABASE, TYPE, DOMAIN, LANGUAGE (or another the server knows). [allInSchema]: the
     * [objects] are schema names and the grant covers everything of that kind in them. [privileges] null is ALL. [grantOption]: `WITH GRANT OPTION`, or for a REVOKE `GRANT OPTION FOR`.
     * [grantees] holds role names, `public`, `$current_user` and `$session_user`.
     */
    data class Grant(val isGrant: Boolean, val kind: String, val allInSchema: Boolean, val objects: List<GrantObject>, val privileges: List<PrivSpec>?, val grantees: List<String>, val grantOption: Boolean, val cascade: Boolean, val grantedBy: String?) : Statement
    /** `GRANT|REVOKE roles TO|FROM members`; the options are null when not written. For a REVOKE with `ADMIN OPTION FOR` and the like, [isGrant] is false and the written option is false. */
    data class GrantRole(val isGrant: Boolean, val roles: List<String>, val members: List<String>, val admin: Boolean?, val inherit: Boolean?, val set: Boolean?, val cascade: Boolean, val grantedBy: String?) : Statement
    /** `ALTER DEFAULT PRIVILEGES [FOR ROLE r...] [IN SCHEMA s...] GRANT|REVOKE ...`: [action] has no objects. */
    data class AlterDefaultPrivileges(val forRoles: List<String>, val schemas: List<String>, val action: Grant) : Statement
    /** `ALTER TABLE|VIEW|MATERIALIZED VIEW|SEQUENCE|SCHEMA|FUNCTION|PROCEDURE|TYPE|DOMAIN name OWNER TO role`: [kind] is TABLE, VIEW, MATVIEW, SEQUENCE, SCHEMA, FUNCTION, PROCEDURE, TYPE or DOMAIN; [newOwner] may be `$current_user` or `$session_user`; [args] are a function's written argument types (null when not written). */
    data class AlterOwner(val kind: String, val name: QName, val newOwner: String, val args: List<TypeRef>?, val ifExists: Boolean) : Statement
    /** `REASSIGN OWNED BY old... TO new` and `DROP OWNED BY role...` (the latter with [newOwner] null). */
    data class OwnedBy(val roles: List<String>, val newOwner: String?, val cascade: Boolean = false) : Statement
    data class DropType(val names: List<QName>, val ifExists: Boolean, val cascade: Boolean, val domain: Boolean = false) : Statement
    /** One `[CONSTRAINT name] CHECK (...)` of a domain; the expression reads the value as `VALUE`. */
    data class DomainCheckDef(val name: String?, val expr: Expr)
    data class CreateDomain(val name: QName, val type: TypeRef, val notNull: Boolean, val default: Expr?, val checks: List<DomainCheckDef>) : Statement
    sealed interface DomainAction {
        data class SetDefault(val expr: Expr) : DomainAction
        data object DropDefault : DomainAction
        data object SetNotNull : DomainAction
        data object DropNotNull : DomainAction
        data class AddCheck(val check: DomainCheckDef) : DomainAction
        data class DropConstraint(val name: String, val ifExists: Boolean) : DomainAction
    }
    data class AlterDomain(val name: QName, val action: DomainAction) : Statement
    /**
     * `CREATE [OR REPLACE] TRIGGER name BEFORE|AFTER|INSTEAD OF events ON table [FOR EACH ROW|STATEMENT] [WHEN (cond)] EXECUTE FUNCTION f(args)`;
     * [events] are INSERT, UPDATE, DELETE, TRUNCATE and [updateColumns] the `UPDATE OF` list (null for all columns).
     */
    data class CreateTrigger(val name: String, val table: QName, val timing: String, val events: List<String>, val updateColumns: List<String>?, val forEachRow: Boolean, val whenCondition: Expr?,
        val function: QName, val args: List<String>, val replace: Boolean,
        /** CREATE CONSTRAINT TRIGGER: AFTER ROW only, optionally deferrable, optionally FROM another table. */ val constraint: Boolean = false, val deferrable: Boolean = false, val initiallyDeferred: Boolean = false, val fromTable: QName? = null) : Statement
    /** `SET CONSTRAINTS ALL | name, ... DEFERRED | IMMEDIATE`; [names] is null for ALL. */
    data class SetConstraints(val names: List<QName>?, val deferred: Boolean) : Statement
    /** The options of a COPY statement (text or CSV; binary is recognised and refused by the engine). */
    data class CopyOptions(val csv: Boolean = false, val binary: Boolean = false, val delimiter: String? = null, val nullString: String? = null, val header: String? = null, val quote: String? = null, val escape: String? = null,
        val forceNotNull: List<String> = emptyList(), val forceNull: List<String> = emptyList(), val forceQuote: List<String>? = null, val encoding: String? = null)
    /** `COPY table [(columns)] | (query) FROM|TO STDIN|STDOUT|'file'|PROGRAM 'cmd' [options]`; [target] is STDIN, STDOUT, FILE or PROGRAM. */
    data class Copy(val table: QName?, val columns: List<String>, val query: Statement?, val from: Boolean, val target: String, val options: CopyOptions) : Statement
    /** `DECLARE name [SCROLL|NO SCROLL] CURSOR [WITH HOLD] FOR query`; [scroll] is null when neither SCROLL nor NO SCROLL was written. */
    data class DeclareCursor(val name: String, val query: Select, val scroll: Boolean?, val hold: Boolean) : Statement
    /** `FETCH|MOVE direction FROM name`: [kind] is FORWARD, BACKWARD, ABSOLUTE or RELATIVE; [count] is null for ALL (NEXT is FORWARD 1, PRIOR BACKWARD 1, FIRST ABSOLUTE 1, LAST ABSOLUTE -1). */
    data class Fetch(val name: String, val kind: String, val count: Long?, val move: Boolean) : Statement
    /** `CLOSE name` or `CLOSE ALL` (name null). */
    data class ClosePortal(val name: String?) : Statement
    data class DropTrigger(val name: String, val table: QName, val ifExists: Boolean) : Statement
    /** One parameter of a function: [mode] is IN, OUT, INOUT, VARIADIC or TABLE. */
    data class FunctionParam(val name: String?, val type: TypeRef, val mode: String, val default: Expr?)
    /**
     * `CREATE [OR REPLACE] FUNCTION|PROCEDURE name (params) [RETURNS ...] LANGUAGE ... AS 'body'`. [returns] is null for a procedure or when there is no RETURNS clause;
     * [returnsSet] is `SETOF`/`TABLE`; [body] is the definition text.
     */
    data class CreateFunction(val name: QName, val params: List<FunctionParam>, val returns: TypeRef?, val returnsSet: Boolean, val language: String, val body: String, val replace: Boolean,
        val procedure: Boolean, val strict: Boolean, val volatility: String,
        /** The statements of a `BEGIN ATOMIC ... END` or `RETURN expr` body, already parsed; [body] is empty then. */ val sqlBody: List<Statement>? = null, val securityDefiner: Boolean = false, val config: List<FnConfig> = emptyList()) : Statement
    /** `CREATE [OR REPLACE] AGGREGATE name (argument types) (sfunc = ..., stype = ..., ...)`; [options] hold the definition values as text (type and function names as written). */
    data class CreateAggregate(val name: QName, val args: List<TypeRef>, val options: Map<String, String>, val replace: Boolean) : Statement
    data class DropAggregate(val targets: List<Pair<QName, List<TypeRef>>>, val ifExists: Boolean, val cascade: Boolean = false) : Statement
    /** `DROP FUNCTION|PROCEDURE name[(argument types)]`; [argTypes] is null when the argument list was left out. */
    data class DropFunction(val targets: List<Pair<QName, List<TypeRef>?>>, val ifExists: Boolean, val procedure: Boolean, val cascade: Boolean = false) : Statement
    /** `DO $$ ... $$` (an anonymous PL/pgSQL block). */
    data class Do(val language: String, val body: String) : Statement
    /** `CALL procedure(args)`. */
    data class Call(val name: QName, val args: List<Expr>) : Statement
    /** `VACUUM` or `ANALYZE` (accepted: there is nothing to reclaim or analyze; the cleanup runs by itself). [tables] are checked to exist. */
    /** Statements Lethe checks and accepts without doing anything: LOCK (a [mode] 1 to 8), REINDEX, CLUSTER, CHECKPOINT, CREATE TABLESPACE; [kind] says which, [name] is the schema, database, index or tablespace named. */
    data class Utility(val kind: String, val tables: List<QName> = emptyList(), val name: String? = null, val mode: Int = 0, val nowait: Boolean = false) : Statement
    data class Maintenance(val vacuum: Boolean, val tables: List<QName>) : Statement
    /** `COMMENT ON <objectType> <names> IS '...'` ([text] null removes it). */
    data class Comment(val objectType: String, val names: List<String>, val text: String?, /** a function's written argument types */ val args: List<TypeRef>? = null) : Statement
    /** One `SET name = value` (or, with a null [value], `RESET name`) of a function; `SET ... FROM CURRENT` is already resolved by the engine ([fromCurrent]). */
    data class FnConfig(val name: String, val value: String?, val fromCurrent: Boolean = false)
    /** `ALTER FUNCTION | PROCEDURE name(args) action...`: what is null was not written. */
    data class AlterFunction(val procedure: Boolean, val name: QName, val args: List<TypeRef>?, val security: Boolean?, val volatility: String?, val strict: Boolean?, val config: List<FnConfig>, val resetAll: Boolean) : Statement
    data class RenameFunction(val procedure: Boolean, val name: QName, val args: List<TypeRef>?, val to: String) : Statement
    data class Listen(val channel: String) : Statement
    /** `UNLISTEN channel`, or `UNLISTEN *` when [channel] is null. */
    data class Unlisten(val channel: String?) : Statement
    data class Notify(val channel: String, val payload: String?) : Statement
    /** `RESET name`, or all settings when [name] is null. */
    data class ResetVariable(val name: String?) : Statement
    /** `ALTER ROLE [r | ALL] [IN DATABASE d] SET/RESET ...`, `ALTER DATABASE d SET/RESET ...`, `ALTER SYSTEM SET/RESET ...`: [scope] is ROLE, DATABASE or SYSTEM, [role] null means all roles, [action] is a [SetVariable] or [ResetVariable]. */
    data class AlterSetting(val scope: String, val role: String?, val database: String?, val action: Statement) : Statement
}

/** Thrown for syntax the engine does not implement yet; the engine answers it with SQLSTATE 0A000 and [feature] in the message. */
/** A statement the parser accepted but PostgreSQL's analysis rejects as a syntax error (SQLSTATE 42601), such as an option that is not valid there. */
internal class InvalidSyntax(message: String, val position: Int? = null) : RuntimeException(message)
internal class UnsupportedSyntax(val feature: String, val position: Int? = null) : RuntimeException("$feature is not supported yet")

/** A statement the grammar accepts but that is wrong in a way only the builder sees (an undefined window name, ...); [sqlState] is what Postgres would answer. */
internal class SemanticError(val sqlState: String, message: String, val position: Int? = null) : RuntimeException(message)
