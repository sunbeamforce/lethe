// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.registry.ext

import com.sunbeamforce.lethe.engine.registry.RegistryRelation

/** The catalog rows one extension adds, by relation (plan M10 W4d, ADR 0027). Object identifiers in the rows are written `~N`: N after the extension's own oid. */
internal interface ExtensionData {
    val name: String
    val relations: Map<String, RegistryRelation>
}
