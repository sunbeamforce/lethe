// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.PgException
import com.sunbeamforce.lethe.engine.types.SqlState
import com.sunbeamforce.lethe.sql.Statement as S

/** `ALTER TABLE ... REPLICA IDENTITY`: which columns identify a row for logical replication (plan M10 W10, stage R). */
internal class ReplicaIdentity(private val s: EngineSession) {
    private val db get() = s.db

    fun alter(table: Table, command: S.AlterCommand.ReplicaIdentity) {
        if (table.foreignServer != null) {
            throw PgException("42809", "ALTER action REPLICA IDENTITY cannot be performed on relation \"${table.name}\"")
                .withDetail("This operation is not supported for foreign tables.")
        }
        val index = if (command.kind == 'i') checkedIndex(table, requireNotNull(command.index)) else null
        val kindBefore = table.replicaIdentity
        val indexBefore = table.replicaIndex
        table.replicaIdentity = command.kind
        table.replicaIndex = index
        s.undo += {
            table.replicaIdentity = kindBefore
            table.replicaIndex = indexBefore
        }
    }

    /** The name of [name] after the checks the server makes for an index that stands for the replica identity. */
    private fun checkedIndex(table: Table, name: String): String {
        val constraint = table.constraints.firstOrNull { it.name == name }
        val plain = table.plainIndexes.containsKey(name)
        val exclusion = table.exclusions.any { it.name == name }
        if (constraint == null && !plain && !exclusion) {
            val elsewhere = db.allTables().any { other ->
                other !== table && other.schema == table.schema &&
                    (other.constraints.any { it.name == name } || other.plainIndexes.containsKey(name))
            }
            if (elsewhere) throw PgException("42809", "\"$name\" is not an index for table \"${table.name}\"")
            val sequence = db.table(table.schema, name) != null || db.view(table.schema, name) != null
            if (sequence) throw PgException("42809", "\"$name\" is not an index")
            throw PgException(SqlState.UNDEFINED_OBJECT, "index \"$name\" for table \"${table.name}\" does not exist")
        }
        if (constraint == null) throw nonUnique(name)
        if (constraint.deferrable) {
            throw PgException("0A000", "cannot use non-immediate index \"$name\" as replica identity")
        }
        if (constraint.where != null) throw PgException("0A000", "cannot use partial index \"$name\" as replica identity")
        if (constraint.keyExprs != null) {
            throw PgException("0A000", "cannot use expression index \"$name\" as replica identity")
        }
        for (column in constraint.columns) {
            if (!table.columns[column].notNull) {
                throw PgException(
                    "42809",
                    "index \"$name\" cannot be used as replica identity because column \"${table.columns[column].name}\" is nullable",
                )
            }
        }
        return name
    }

    /** Dropping NOT NULL on a column of the replica identity index is refused. */
    fun requireNotKeyColumn(table: Table, column: String) {
        val name = table.replicaIndex ?: return
        if (table.replicaIdentity != 'i') return
        val constraint = table.constraints.firstOrNull { it.name == name } ?: return
        val index = table.columnIndex(column)
        if (index in constraint.columns && !constraint.primary) {
            throw PgException("42P16", "column \"$column\" is in index used as replica identity")
        }
    }

    /** REPLICA IDENTITY on a view or a sequence is refused with the server's wording. */
    fun refuseOnNonTable(st: S.AlterTable, schema: String) {
        if (st.commands.none { it is S.AlterCommand.ReplicaIdentity }) return
        val view = db.view(schema, st.table.name)
        val sequence = db.sequence(schema, st.table.name)
        if (view == null && sequence == null) return
        val kind = if (view != null) "views" else "sequences"
        throw PgException("42809", "ALTER action REPLICA IDENTITY cannot be performed on relation \"${st.table.name}\"")
            .withDetail("This operation is not supported for $kind.")
    }

    private fun nonUnique(name: String) = PgException("42809", "cannot use non-unique index \"$name\" as replica identity")
}
