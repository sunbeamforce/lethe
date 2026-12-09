// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

/**
 * An error with a Postgres SQLSTATE. Messages follow Postgres's wording where known; differential tests compare the SQLSTATE
 * (message text is never compared, ADR 0005), but matching text makes client errors identical.
 */
internal class PgException(val sqlState: String, message: String) : RuntimeException(message) {
    /** Optional ErrorResponse fields: D detail, n constraint, t table, c column, s schema, P position. */
    public var hint: String? = null
    /** The `R` field: the server routine that raised the error (clients such as pgjdbc recognise `RevalidateCachedQuery`). */
    public var routine: String? = null
internal var detail: String? = null; var dataType: String? = null; var constraint: String? = null; var table: String? = null; var column: String? = null; var schema: String? = null; var position: Int? = null
    public fun withDetail(d: String) = apply { detail = d }
    public fun onConstraint(schema: String, table: String?, constraint: String) = apply { this.schema = schema; this.table = table; this.constraint = constraint }
    /** The `d` field: the data type (a domain) the error is about. */
    public fun withDatatype(schema: String, name: String) = apply { this.schema = schema; this.dataType = name }
    public fun onColumn(schema: String, table: String, column: String) = apply { this.schema = schema; this.table = table; this.column = column }

    init { require(SqlState.isValid(sqlState)) { "not a SQLSTATE: $sqlState" } }

    /** The first two characters of the SQLSTATE: the error class clients usually switch on (22 data exception, 23 integrity violation, ...). */
    public val errorClass: String get() = sqlState.substring(0, 2)

    /** The fields of a pgwire ErrorResponse for this error, keyed by field code (S severity, V severity non-localized, C code, M message). */
    public fun errorFields(severity: String = "ERROR"): Map<Char, String> = linkedMapOf('S' to severity, 'V' to severity, 'C' to sqlState, 'M' to (message ?: "")).also { m ->
        position?.let { m['P'] = it.toString() }; routine?.let { m['R'] = it }; detail?.let { m['D'] = it }; hint?.let { m['H'] = it }; schema?.let { m['s'] = it }; table?.let { m['t'] = it }; column?.let { m['c'] = it }; dataType?.let { m['d'] = it }; constraint?.let { m['n'] = it }; constraint?.let { m['n'] = it }
    }

    public companion object {
        public fun invalidInput(type: String, input: String) = PgException(SqlState.INVALID_TEXT_REPRESENTATION, "invalid input syntax for type $type: \"$input\"")
        public fun outOfRangeInput(type: String, input: String) = PgException(SqlState.NUMERIC_VALUE_OUT_OF_RANGE, "value \"$input\" is out of range for type $type")
        public fun outOfRange(type: String) = PgException(SqlState.NUMERIC_VALUE_OUT_OF_RANGE, "$type out of range")
        public fun divisionByZero() = PgException(SqlState.DIVISION_BY_ZERO, "division by zero")
        public fun stringTooLong(typeName: String) = PgException(SqlState.STRING_DATA_RIGHT_TRUNCATION, "value too long for type $typeName")
        public fun invalidDatetime(type: String, input: String) = PgException(SqlState.INVALID_DATETIME_FORMAT, "invalid input syntax for type $type: \"$input\"")
        public fun datetimeOutOfRange(type: String, input: String) = PgException(SqlState.DATETIME_FIELD_OVERFLOW, "$type out of range: \"$input\"")
        public fun invalidEscape(message: String) = PgException(SqlState.INVALID_ESCAPE_SEQUENCE, message)
        public fun invalidParameter(message: String) = PgException(SqlState.INVALID_PARAMETER_VALUE, message)
    }
}

/** The SQLSTATE codes the engine raises, by their standard names (Postgres appendix A). Add a code here before raising it. */
internal object SqlState {
    public const val FEATURE_NOT_SUPPORTED = "0A000"
    public const val STRING_DATA_RIGHT_TRUNCATION = "22001"
    public const val NUMERIC_VALUE_OUT_OF_RANGE = "22003"
    public const val INVALID_DATETIME_FORMAT = "22007"
    public const val DATETIME_FIELD_OVERFLOW = "22008"
    public const val INVALID_TIME_ZONE_DISPLACEMENT_VALUE = "22009"
    public const val DIVISION_BY_ZERO = "22012"
    public const val INTERVAL_FIELD_OVERFLOW = "22015"
    public const val CHARACTER_NOT_IN_REPERTOIRE = "22021"
    public const val INVALID_PARAMETER_VALUE = "22023"
    public const val INVALID_ESCAPE_SEQUENCE = "22025"
    public const val INVALID_TEXT_REPRESENTATION = "22P02"
    public const val CANNOT_COERCE = "42846"
    public const val DUPLICATE_TABLE = "42P07"
    public const val UNDEFINED_TABLE = "42P01"
    public const val UNDEFINED_COLUMN = "42703"
    public const val UNDEFINED_FUNCTION = "42883"
    public const val AMBIGUOUS_COLUMN = "42702"
    public const val DUPLICATE_COLUMN = "42701"
    public const val DATATYPE_MISMATCH = "42804"
    public const val INDETERMINATE_DATATYPE = "42P18"
    public const val SYNTAX_ERROR = "42601"
    public const val UNDEFINED_OBJECT = "42704"
    public const val INVALID_SCHEMA_NAME = "3F000"
    public const val NOT_NULL_VIOLATION = "23502"
    public const val UNIQUE_VIOLATION = "23505"
    public const val IN_FAILED_SQL_TRANSACTION = "25P02"
    public const val INVALID_COLUMN_REFERENCE = "42P10"
    public const val TOO_MANY_ARGUMENTS = "54023"
    public const val FOREIGN_KEY_VIOLATION = "23503"
    public const val CHECK_VIOLATION = "23514"
    public const val DEPENDENT_OBJECTS_STILL_EXIST = "2BP01"
    public const val GENERATED_ALWAYS = "428C9"
    public const val GROUPING_ERROR = "42803"
    public const val INVALID_TABLE_DEFINITION = "42P16"
    public const val DUPLICATE_OBJECT = "42710"

    /** Five characters, digits and upper-case letters. */
    public fun isValid(code: String) = code.length == 5 && code.all { it in '0'..'9' || it in 'A'..'Z' }
}
