// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*

/** The geometric types have no equality or ordering operator class, so sorting and DISTINCT on them is refused as the server does. */
internal fun requireOrdering(t: PgType) {
    if (t === JsonPathType) throw PgException(SqlState.UNDEFINED_FUNCTION, "could not identify an ordering operator for type jsonpath")
    if (t === Xml) throw PgException(SqlState.UNDEFINED_FUNCTION, "could not identify an ordering operator for type xml")
    if (t is GeoType) throw PgException(SqlState.UNDEFINED_FUNCTION, "could not identify an ordering operator for type ${t.name}")
}

internal fun requireEquality(t: PgType) {
    if (t === JsonPathType) throw PgException(SqlState.UNDEFINED_FUNCTION, "could not identify an equality operator for type jsonpath")
    if (t === Xml) throw PgException(SqlState.UNDEFINED_FUNCTION, "could not identify an equality operator for type xml")
    if (t is GeoType) throw PgException(SqlState.UNDEFINED_FUNCTION, "could not identify an equality operator for type ${t.name}")
}
