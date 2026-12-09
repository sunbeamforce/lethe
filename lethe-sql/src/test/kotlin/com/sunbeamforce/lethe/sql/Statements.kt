// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.sql

/** The statement inventory (`statements.tsv`, produced by lethe-bench `StatementInventoryTest`): group, file, index, syntaxValid(1/0), oracleState, sql. */
data class Stmt(val group: String, val file: String, val index: Int, val valid: Boolean, val sql: String)

object Statements {
    private fun unescape(s: String): String {
        val b = StringBuilder(); var i = 0
        while (i < s.length) { val c = s[i]; if (c == '\\' && i + 1 < s.length) { i++; b.append(when (s[i]) { 'n' -> '\n'; 't' -> '\t'; else -> s[i] }) } else b.append(c); i++ }
        return b.toString()
    }

    val all: List<Stmt> by lazy {
        Statements::class.java.getResourceAsStream("/statements.tsv")!!.bufferedReader().readLines().filter { it.isNotBlank() }.map { l ->
            val f = l.split('\t', limit = 6)
            Stmt(f[0], f[1], f[2].toInt(), f[3] == "1", unescape(f[5]))
        }
    }
}
