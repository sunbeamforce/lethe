// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.PgType

/** [untyped]: the column is an untyped literal that was given the type text only because nothing else decided it (a set operation may still choose another type). */
internal class ColumnInfo(public val name: String, public val type: PgType, public val untyped: Boolean = false, /** The collation text in this output column is ordered by (see [Bound.collation]); null for the database default. */ public val collation: String? = null)

/** The outcome of one statement. [tag] is the pgwire CommandComplete tag (`INSERT 0 1`, `SELECT 3`, `CREATE TABLE`). */
internal sealed class Result(public val tag: String) {
internal class Rows(val columns: List<ColumnInfo>, val rows: List<Array<Any?>>, tag: String = "SELECT ${rows.size}") : Result(tag)
internal class Command(tag: String, val count: Long = 0) : Result(tag)
    /** `COPY ... TO STDOUT`: the output lines, which the server sends as CopyData messages. */
internal class CopyOut(val columns: List<ColumnInfo>, val lines: List<ByteArray>, rows: Long) : Result("COPY $rows")
    /** `COPY ... FROM STDIN` started: the server asks the client for data and hands it to [EngineSession.completeCopyIn]. */
internal class CopyIn(val columnCount: Int, internal val consume: (ByteArray) -> Long) : Result("COPY")
}

/** A parsed and analyzed statement: parameter types and result columns are known, so a client can describe it before executing. */
internal class Prepared internal constructor(val sql: String, val paramTypes: List<PgType>, columns: List<ColumnInfo>?, internal val control: Boolean = false, internal var run: (List<Any?>) -> Result) {
    /** The result columns the client was told about (replaced when the statement is analyzed again after a schema change). */
    internal var columns: List<ColumnInfo>? = columns; internal set

    /** The database's schema generation this statement was analyzed under; -1 for statements that never need re-analysis. */
    internal var generation: Long = -1
}
