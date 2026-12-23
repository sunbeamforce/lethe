// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.PgException
import com.sunbeamforce.lethe.engine.types.SqlState
import com.sunbeamforce.lethe.sql.Statement as S

/**
 * Foreign tables (plan M10 W10, stage F2): tables that belong to a foreign server. Lethe has no wrapper handler, so a
 * foreign table can be created, altered, dropped and listed, but never read or written: every such use fails as the
 * server does for a wrapper without a handler.
 */
internal class ForeignTables(private val s: EngineSession) {
    private val db get() = s.db

    /** The server a CREATE FOREIGN TABLE names, after the checks the server makes before it creates anything. */
    fun serverFor(st: S.CreateTable): ForeignServer? {
        val name = st.foreignServer ?: return null
        if (st.likes.isNotEmpty() && s.engine.version.major < 18) {
            throw PgException("0A000", "LIKE is not supported for creating foreign tables")
        }
        if (st.inherits.isNotEmpty()) {
            st.inherits.forEach { s.relationOf(it) }          // a parent that does not exist is the server's error first
            throw unsupported("INHERITS on a foreign table")
        }
        refuseConstraints(st)
        val server = db.foreign.server(name) ?: throw PgException(SqlState.UNDEFINED_OBJECT, "server \"$name\" does not exist")
        if (s.enforce.active() && !s.grants.holds(s.enforce.role(), 'V', server.owner.ifEmpty { "postgres" }, server.acl, 'U')) {
            s.enforce.denied("foreign server", server.name)
        }
        return server
    }

    private fun refuseConstraints(st: S.CreateTable) {
        for (column in st.columns) {
            if (column.primaryKey) throw keyUnsupported("primary key")
            if (column.unique) throw keyUnsupported("unique")
            if (column.references != null) throw keyUnsupported("foreign key")
            if (column.identity != null || column.generated != null) throw unsupported("generated and identity columns on a foreign table")
            if (column.type.name in SERIAL_TYPES) throw unsupported("serial columns on a foreign table")
        }
        for (constraint in st.constraints) {
            when (constraint) {
                is S.TableConstraint.PrimaryKey -> throw keyUnsupported("primary key")
                is S.TableConstraint.Unique -> throw keyUnsupported("unique")
                is S.TableConstraint.ForeignKey -> throw keyUnsupported("foreign key")
                is S.TableConstraint.Exclusion -> throw keyUnsupported("exclusion")
                else -> {}
            }
        }
    }

    /** ALTER TABLE ... ADD <constraint> on a foreign table: only CHECK and NOT NULL exist there. */
    fun refuseConstraint(constraint: S.TableConstraint) {
        when (constraint) {
            is S.TableConstraint.PrimaryKey -> throw keyUnsupported("primary key")
            is S.TableConstraint.Unique -> throw keyUnsupported("unique")
            is S.TableConstraint.ForeignKey -> throw keyUnsupported("foreign key")
            is S.TableConstraint.Exclusion -> throw keyUnsupported("exclusion")
            else -> {}
        }
    }

    private fun keyUnsupported(kind: String) = PgException("0A000", "$kind constraints are not supported on foreign tables")

    private fun unsupported(what: String) = PgException(SqlState.FEATURE_NOT_SUPPORTED, "$what is not supported yet")

    /** Makes [table] a foreign table of [server] with the options the statement wrote. */
    fun mark(table: Table, server: ForeignServer, st: S.CreateTable) {
        table.foreignServer = server
        table.foreignOptions = s.foreignData.applyOptions(emptyList(), st.foreignOptions)
        for ((column, options) in st.columnOptions) {
            table.columnForeignOptions[column] = s.foreignData.applyOptions(emptyList(), options)
        }
    }

    /** Any read or write of a foreign table: the wrapper has no handler. */
    fun noHandler(table: Table): Nothing {
        val wrapper = table.foreignServer?.wrapper?.name.orEmpty()
        throw PgException("55000", "foreign-data wrapper \"$wrapper\" has no handler")
    }

    /** Statements that cannot touch a foreign table at all: [what] says what the server calls the failed operation. */
    fun refuse(table: Table, what: String, sqlState: String = "42809"): Nothing =
        throw PgException(sqlState, "cannot $what relation \"${table.name}\"")
            .withDetail("This operation is not supported for foreign tables.")

    // ---- ALTER FOREIGN TABLE -------------------------------------------------------------------------------------------

    fun alterOptions(table: Table, command: S.AlterCommand.ForeignOptions) {
        val before = table.foreignOptions
        table.foreignOptions = s.foreignData.applyOptions(before, command.options)
        s.undo += { table.foreignOptions = before }
    }

    fun alterColumnOptions(table: Table, command: S.AlterCommand.ColumnForeignOptions) {
        if (table.columns.none { it.name == command.column }) {
            throw PgException(
                SqlState.UNDEFINED_COLUMN,
                "column \"${command.column}\" of relation \"${table.name}\" does not exist",
            )
        }
        val before = table.columnForeignOptions[command.column].orEmpty()
        val after = s.foreignData.applyOptions(before, command.options)
        if (after.isEmpty()) table.columnForeignOptions.remove(command.column) else table.columnForeignOptions[command.column] = after
        s.undo += { if (before.isEmpty()) table.columnForeignOptions.remove(command.column) else table.columnForeignOptions[command.column] = before }
    }

    private companion object {
        val SERIAL_TYPES = setOf("serial", "bigserial", "smallserial", "serial4", "serial8", "serial2")
    }
}
