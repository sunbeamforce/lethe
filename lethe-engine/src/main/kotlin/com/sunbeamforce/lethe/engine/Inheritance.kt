// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.PgException
import com.sunbeamforce.lethe.engine.types.SqlState
import com.sunbeamforce.lethe.engine.types.TypeSupport
import com.sunbeamforce.lethe.sql.QName
import com.sunbeamforce.lethe.sql.Statement as S

/**
 * Table inheritance (`CREATE TABLE ... INHERITS`, `ALTER TABLE ... INHERIT`): what a table takes from its parents when
 * it is made, what happens to the tables below a table when it is altered, and the errors of changing what a parent
 * defines. Partitions are a separate mechanism (`Table.partitions`).
 *
 * [alter] applies one ALTER TABLE command to a table without the checks that apply to a statement written by a user.
 */
internal class Inheritance(
    private val s: EngineSession,
    private val alter: (Table, S.AlterCommand) -> Unit,
) {
    /**
     * What a table that inherits takes from its parents besides the column list: how many parents define each column,
     * the columns only the parents define, the CHECK constraints, and the columns whose NOT NULL the table also wrote.
     */
    class Info(
        val counts: Map<String, Int>,
        val inheritedOnly: Set<String>,
        val checks: List<CheckConstraint>,
        val localNotNull: Set<String>,
    )

    // ---- CREATE TABLE ... INHERITS ----------------------------------------------------------------------------------

    /** The table named in INHERITS: an ordinary table, not a view, a partition or a partitioned table. */
    fun parentNamed(name: QName): Table {
        val relation = s.relationOf(name)
        val table = relation as? Table
        if (table == null || table.matviewQuery != null) {
            throw PgException("42809", "inherited relation \"${name.name}\" is not a table or foreign table")
        }
        if (table.partitionKey != null) {
            throw PgException("42809", "cannot inherit from partitioned table \"${name.name}\"")
        }
        if (table.partitionParent != null) throw PgException("42809", "cannot inherit from partition \"${name.name}\"")
        return table
    }

    /** The parents of a new table, each named once. */
    fun parentsNamed(names: List<QName>): List<Table> {
        val parents = names.map { parentNamed(it) }
        val twice = parents.firstOrNull { p -> parents.count { it === p } > 1 }
        if (twice != null) {
            throw PgException(SqlState.DUPLICATE_TABLE, "relation \"${twice.name}\" would be inherited from more than once")
        }
        return parents
    }

    /**
     * The columns of a table that inherits: those of the parents in order (a name several parents define is merged:
     * the types must be the same, so must the defaults), where a column the table writes itself is merged into that
     * place, then the columns only the table writes. The parents' CHECK constraints come along.
     */
    fun merge(parents: List<Table>, own: List<Column>): Pair<List<Column>, Info> {
        val merged = LinkedHashMap<String, Column>()
        val counts = HashMap<String, Int>()
        for (parent in parents) {
            for (column in parent.columns) mergeParentColumn(merged, counts, column)
        }
        val written = HashSet<String>()
        val writtenNotNull = HashSet<String>()
        for (column in own) {
            val inherited = merged[column.name]
            if (inherited == null) {
                merged[column.name] = column
                continue
            }
            requireSameType(inherited, column)
            notice("merging column \"${column.name}\" with inherited definition")
            merged[column.name] = inherited.copy(
                notNull = inherited.notNull || column.notNull,
                default = column.default ?: inherited.default,
            )
            written += column.name
            if (column.notNull) writtenNotNull += column.name
        }
        val info = Info(counts, counts.keys - written, inheritedChecks(parents), writtenNotNull)
        return merged.values.toList() to info
    }

    private fun mergeParentColumn(merged: MutableMap<String, Column>, counts: MutableMap<String, Int>, column: Column) {
        val seen = merged[column.name]
        if (seen == null) {
            merged[column.name] = column.copy(identity = null)
            counts[column.name] = 1
            return
        }
        requireSameType(seen, column)
        notice("merging multiple inherited definitions of column \"${column.name}\"")
        val conflict = seen.default != null && column.default != null && seen.default != column.default
        if (conflict) {
            throw PgException("42611", "column \"${column.name}\" inherits conflicting default values")
                .also { it.hint = "To resolve the conflict, specify a default explicitly." }
        }
        merged[column.name] = seen.copy(
            notNull = seen.notNull || column.notNull,
            default = seen.default ?: column.default,
        )
        counts[column.name] = (counts[column.name] ?: 0) + 1
    }

    private fun inheritedChecks(parents: List<Table>): List<CheckConstraint> {
        val checks = ArrayList<CheckConstraint>()
        for (parent in parents) {
            for (check in parent.checks) {
                val seen = checks.firstOrNull { it.name == check.name }
                if (seen == null) {
                    checks += CheckConstraint(check.name, check.expr, 1, false)
                    continue
                }
                if (seen.expr != check.expr) {
                    throw PgException(
                        "42710",
                        "check constraint name \"${check.name}\" appears multiple times but with different expressions",
                    )
                }
                seen.inhCount++
            }
        }
        return checks
    }

    /** Puts the structure of a new table that inherits into the table and its parents. */
    fun link(table: Table, parents: List<Table>, info: Info) {
        table.checks.addAll(0, info.checks)
        table.columnInhCount.putAll(info.counts)
        table.columnInheritedOnly.addAll(info.inheritedOnly)
        table.columnLocalNotNull.addAll(info.localNotNull)
        table.inheritParents.addAll(parents)
        parents.forEach { it.inheritChildren += table }
        s.undo += { parents.forEach { it.inheritChildren -= table } }
    }

    // ---- DROP TABLE -------------------------------------------------------------------------------------------------

    /** DROP TABLE of a table that others inherit from fails unless CASCADE says they go with it. */
    fun requireNoChildren(table: Table, cascade: Boolean) {
        if (table.inheritChildren.isEmpty() || cascade) return
        val children = table.inheritChildren.joinToString("\n") { "table ${it.name} depends on table ${table.name}" }
        throw PgException(
            SqlState.DEPENDENT_OBJECTS_STILL_EXIST,
            "cannot drop table ${table.name} because other objects depend on it",
        ).withDetail(children).also { it.hint = "Use DROP ... CASCADE to drop the dependent objects too." }
    }

    /** Takes [tables] out of the child lists of their parents; the result puts them back (for the undo). */
    fun unlink(tables: List<Table>): () -> Unit {
        val links = tables.flatMap { child -> child.inheritParents.map { parent -> parent to child } }
        links.forEach { (parent, child) -> parent.inheritChildren.remove(child) }
        return { links.forEach { (parent, child) -> parent.inheritChildren += child } }
    }

    // ---- ALTER TABLE ------------------------------------------------------------------------------------------------

    /**
     * What a table that inherits (or is inherited from) may not be asked to do: change what its parents define,
     * or be told ONLY where its children have to follow.
     */
    fun guard(table: Table, command: S.AlterCommand, only: Boolean) {
        fun inherited(column: String) = (table.columnInhCount[column] ?: 0) > 0
        val hasChildren = only && table.inheritChildren.isNotEmpty()
        when (command) {
            is S.AlterCommand.DropColumn ->
                if (inherited(command.name)) throw invalid("cannot drop inherited column \"${command.name}\"")
            is S.AlterCommand.RenameColumn ->
                if (inherited(command.from)) throw invalid("cannot rename inherited column \"${command.from}\"")
            is S.AlterCommand.AlterType ->
                if (inherited(command.column)) throw invalid("cannot alter inherited column \"${command.column}\"")
            is S.AlterCommand.DropNotNull -> {
                // from PostgreSQL 18 an inherited NOT NULL is a constraint of the parent that the child cannot drop
                val constraint = table.notNullNames[command.column]
                val inheritedNotNull = inherited(command.column) && command.column !in table.columnLocalNotNull
                if (s.engine.version.major >= 18 && inheritedNotNull && constraint != null) {
                    throw invalid("cannot drop inherited constraint \"$constraint\" of relation \"${table.name}\"")
                }
            }
            is S.AlterCommand.DropConstraint -> {
                val check = table.checks.firstOrNull { it.name == command.name }
                if (check != null && check.inhCount > 0) {
                    throw invalid("cannot drop inherited constraint \"${command.name}\" of relation \"${table.name}\"")
                }
            }
            is S.AlterCommand.AddColumn ->
                if (hasChildren) throw invalid("column must be added to child tables too")
            is S.AlterCommand.AddConstraint ->
                if (hasChildren && command.constraint is S.TableConstraint.Check) {
                    throw invalid("constraint must be added to child tables too")
                }
            else -> {}
        }
    }

    /**
     * A change to a table follows to the tables that inherit from it: a column or CHECK they lack is added, one they
     * have is merged and counted, a dropped one goes unless the child also declared it.
     * [wasCheck]: the constraint a DropConstraint names was a CHECK.
     */
    fun propagate(table: Table, command: S.AlterCommand, wasCheck: Boolean) {
        for (child in table.inheritChildren.toList()) {
            val reachesBelow = when (command) {
                is S.AlterCommand.AddColumn -> addColumnBelow(table, child, command)
                is S.AlterCommand.DropColumn -> dropColumnBelow(child, command)
                is S.AlterCommand.RenameColumn -> renameColumnBelow(child, command)
                is S.AlterCommand.SetNotNull,
                is S.AlterCommand.DropNotNull,
                is S.AlterCommand.SetDefault,
                is S.AlterCommand.AlterType -> {
                    alter(child, command)
                    true
                }
                is S.AlterCommand.AddConstraint -> addCheckBelow(table, child, command)
                is S.AlterCommand.DropConstraint -> wasCheck && dropCheckBelow(child, command)
                else -> false
            }
            if (reachesBelow) propagate(child, command, wasCheck)
        }
    }

    private fun addColumnBelow(parent: Table, child: Table, command: S.AlterCommand.AddColumn): Boolean {
        val name = command.column.name
        val have = child.columns.firstOrNull { it.name == name }
        val mine = parent.columns.first { it.name == name }
        if (have == null) {
            alter(child, command)
            setInhCount(child, name, 1)
            setInheritedOnly(child, name, true)
            return true
        }
        if (typeText(have) != typeText(mine)) {
            throw PgException(
                SqlState.DATATYPE_MISMATCH,
                "child table \"${child.name}\" has different type for column \"$name\"",
            )
        }
        notice("merging definition of column \"$name\" for child \"${child.name}\"")
        setInhCount(child, name, (child.columnInhCount[name] ?: 0) + 1)
        return true
    }

    private fun dropColumnBelow(child: Table, command: S.AlterCommand.DropColumn): Boolean {
        if (child.columns.none { it.name == command.name }) return false
        val count = child.columnInhCount[command.name] ?: 0
        val goesAway = count <= 1 && command.name in child.columnInheritedOnly
        if (goesAway) {
            alter(child, command)
            setInhCount(child, command.name, null)
        } else {
            setInhCount(child, command.name, count - 1)
        }
        setInheritedOnly(child, command.name, false)
        return goesAway
    }

    private fun renameColumnBelow(child: Table, command: S.AlterCommand.RenameColumn): Boolean {
        alter(child, command)
        val count = child.columnInhCount[command.from]
        val inheritedOnly = command.from in child.columnInheritedOnly
        setInhCount(child, command.from, null)
        setInhCount(child, command.to, count)
        setInheritedOnly(child, command.from, false)
        if (inheritedOnly) setInheritedOnly(child, command.to, true)
        return true
    }

    private fun addCheckBelow(parent: Table, child: Table, command: S.AlterCommand.AddConstraint): Boolean {
        val constraint = command.constraint as? S.TableConstraint.Check ?: return false
        val mine = parent.checks.last()
        val have = child.checks.firstOrNull { it.name == mine.name }
        if (have != null) {
            have.inhCount++
            s.undo += { have.inhCount-- }
            return true
        }
        alter(child, S.AlterCommand.AddConstraint(constraint.copy(name = mine.name)))
        child.checks.firstOrNull { it.name == mine.name }?.let { added ->
            added.inhCount = 1
            added.local = false
        }
        return true
    }

    private fun dropCheckBelow(child: Table, command: S.AlterCommand.DropConstraint): Boolean {
        val check = child.checks.firstOrNull { it.name == command.name } ?: return false
        val before = check.inhCount
        check.inhCount = maxOf(0, check.inhCount - 1)
        s.undo += { check.inhCount = before }
        if (check.inhCount > 0 || check.local) return false
        alter(child, command)
        return true
    }

    // ---- ALTER TABLE child INHERIT parent / NO INHERIT parent -----------------------------------------------------

    /**
     * `ALTER TABLE child INHERIT parent`: the child must already have the parent's columns with the same types, NOT NULL
     * where the parent has it, and the parent's CHECK constraints.
     */
    fun inherit(child: Table, parentName: QName) {
        val parent = parentNamed(parentName)
        if (parent === child) throw circular(child, parent)
        if (child.inheritParents.any { it === parent }) {
            throw PgException(SqlState.DUPLICATE_TABLE, "relation \"${parent.name}\" would be inherited from more than once")
        }
        if (child.inheritanceTree().any { it === parent }) throw circular(parent, child)
        requireFits(child, parent)
        for (column in parent.columns) {
            setInhCount(child, column.name, (child.columnInhCount[column.name] ?: 0) + 1)
        }
        for (check in parent.checks) {
            val mine = child.checks.first { it.name == check.name }
            mine.inhCount++
            s.undo += { mine.inhCount-- }
        }
        parent.inheritChildren += child
        child.inheritParents += parent
        s.undo += {
            parent.inheritChildren -= child
            child.inheritParents -= parent
        }
    }

    private fun circular(parent: Table, child: Table) =
        PgException(SqlState.DUPLICATE_TABLE, "circular inheritance not allowed")
            .withDetail("\"${parent.name}\" is already a child of \"${child.name}\".")

    private fun requireFits(child: Table, parent: Table) {
        for (column in parent.columns) {
            val mine = child.columns.firstOrNull { it.name == column.name }
                ?: throw PgException(SqlState.DATATYPE_MISMATCH, "child table is missing column \"${column.name}\"")
            if (typeText(mine) != typeText(column)) {
                throw PgException(
                    SqlState.DATATYPE_MISMATCH,
                    "child table \"${child.name}\" has different type for column \"${column.name}\"",
                )
            }
            if (column.notNull && !mine.notNull) {
                throw PgException(
                    SqlState.DATATYPE_MISMATCH,
                    "column \"${column.name}\" in child table must be marked NOT NULL",
                )
            }
        }
        for (check in parent.checks) {
            if (child.checks.none { it.name == check.name && it.expr == check.expr }) {
                throw PgException(SqlState.DATATYPE_MISMATCH, "child table is missing constraint \"${check.name}\"")
            }
        }
    }

    /** `ALTER TABLE child NO INHERIT parent`: what the child had only from that parent becomes the child's own. */
    fun noInherit(child: Table, parentName: QName) {
        val parent = s.relationOf(parentName) as? Table
        if (parent == null || child.inheritParents.none { it === parent }) {
            throw PgException(
                SqlState.UNDEFINED_TABLE,
                "relation \"${parentName.name}\" is not a parent of relation \"${child.name}\"",
            )
        }
        for (column in parent.columns) {
            val count = (child.columnInhCount[column.name] ?: 1) - 1
            setInhCount(child, column.name, count)
            if (count <= 0) setInheritedOnly(child, column.name, false)
        }
        for (check in parent.checks) {
            val mine = child.checks.firstOrNull { it.name == check.name } ?: continue
            val before = mine.inhCount to mine.local
            mine.inhCount = maxOf(0, mine.inhCount - 1)
            if (mine.inhCount == 0) mine.local = true
            s.undo += {
                mine.inhCount = before.first
                mine.local = before.second
            }
        }
        parent.inheritChildren -= child
        child.inheritParents -= parent
        s.undo += {
            parent.inheritChildren += child
            child.inheritParents += parent
        }
    }

    // ---- helpers ----------------------------------------------------------------------------------------------------

    private fun invalid(message: String) = PgException("42P16", message)

    private fun typeText(column: Column) = TypeSupport.display(column.domain ?: column.type)

    private fun requireSameType(inherited: Column, other: Column) {
        if (typeText(inherited) == typeText(other)) return
        throw PgException(SqlState.DATATYPE_MISMATCH, "column \"${other.name}\" has a type conflict")
            .also { it.detail = typeText(inherited) + " versus " + typeText(other) }
    }

    private fun notice(message: String) {
        s.notices += PgNotice("NOTICE", "00000", message)
    }

    private fun setInhCount(table: Table, column: String, count: Int?) {
        val before = table.columnInhCount[column]
        if (count == null || count <= 0) table.columnInhCount.remove(column) else table.columnInhCount[column] = count
        s.undo += { if (before == null) table.columnInhCount.remove(column) else table.columnInhCount[column] = before }
    }

    private fun setInheritedOnly(table: Table, column: String, on: Boolean) {
        val before = column in table.columnInheritedOnly
        if (on) table.columnInheritedOnly += column else table.columnInheritedOnly -= column
        s.undo += { if (before) table.columnInheritedOnly += column else table.columnInheritedOnly -= column }
    }
}
