// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.sql

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class JsonReaderTest {
    @Test fun parsesAllValueKinds() {
        val v = JsonReader.parse("""{"a":[1,-2.5,"x\né\"",true,false,null],"b":{}}""")
        assertEquals(6, v["a"]!!.items.size)
        assertEquals(1, (v["a"]!![0] as Json.Num).int)
        assertEquals(-2.5, (v["a"]!![1] as Json.Num).double)
        assertEquals("x\né\"", v["a"]!![2]!!.str)
        assertEquals(Json.Bool(true), v["a"]!![3])
        assertEquals(Json.Null, v["a"]!![5])
        assertEquals(Json.Obj(emptyMap()), v["b"])
    }

    @Test fun rejectsMalformedInput() {
        assertThrows(JsonReader.JsonException::class.java) { JsonReader.parse("""{"a":""") }
        assertThrows(JsonReader.JsonException::class.java) { JsonReader.parse("[1,]x") }
        assertThrows(JsonReader.JsonException::class.java) { JsonReader.parse("""{"a":1} x""") }
    }

    @Test fun everyCorpusTreeParses() {
        for (s in Statements.all.filter { it.valid }) {
            val text = (PgQuery.parseJson(s.sql) as ParseOutcome.Ok).value
            JsonReader.parse(text)
        }
    }
}
