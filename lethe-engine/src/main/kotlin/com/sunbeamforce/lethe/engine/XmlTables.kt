// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import com.sunbeamforce.lethe.sql.XmlTableRef
import org.w3c.dom.Node
import org.w3c.dom.NodeList
import javax.xml.namespace.NamespaceContext
import javax.xml.xpath.XPath
import javax.xml.xpath.XPathConstants
import javax.xml.xpath.XPathExpressionException
import javax.xml.xpath.XPathFactory

/** `XMLTABLE` in FROM: one row per node the row path finds in the document, one column per column path. */
internal object XmlTables {
    fun plan(q: Queries, item: XmlTableRef, a: Analyzer, outer: Scope?): Queries.FromPlan {
        val argScope = if (outer == null) Scope.EMPTY else Scope.EMPTY.withParent(outer)
        val doc = a.coerce(a.bind(item.doc, argScope), Xml)
        val rowPath = a.coerce(a.bind(item.row, argScope), Text)
        val namespaces = LinkedHashMap<String, String>()
        for ((prefix, uri) in item.namespaces) {
            if (prefix == null) throw PgException(SqlState.FEATURE_NOT_SUPPORTED, "DEFAULT namespace is not supported")
            namespaces[prefix] = (a.coerce(a.bind(uri, Scope.EMPTY), Text) as? BConst)?.value as? String ?: throw PgException(SqlState.SYNTAX_ERROR, "namespace URI must be a constant")
        }
        if (item.columns.count { it.ordinality } > 1) throw PgException(SqlState.SYNTAX_ERROR, "only one FOR ORDINALITY column is allowed")
        item.columns.groupBy { it.name }.filter { it.value.size > 1 }.keys.firstOrNull()?.let { throw PgException(SqlState.SYNTAX_ERROR, "column name \"$it\" is not unique") }
        val types: List<PgType> = item.columns.map { if (it.ordinality) Int4 else TypeSupport.unwrap(TypeSupport.resolve(it.type!!)) }
        val paths = item.columns.map { c -> c.path?.let { a.coerce(a.bind(it, argScope), Text) } }
        val defaults = item.columns.mapIndexed { i, c -> c.default?.let { a.coerce(a.bind(it, argScope), types[i]) } }
        val names = item.columns.mapIndexed { i, c -> item.columnAliases.getOrNull(i) ?: c.name }
        val scope = Scope(item.columns.indices.map { ScopeColumn(item.alias ?: "xmltable", names[it], types[it], it) })
        return Queries.FromPlan(scope) { ctx, _ ->
            val text = doc.eval(emptyArray(), ctx) as PgXml? ?: return@FromPlan emptyList()
            val path = rowPath.eval(emptyArray(), ctx) as String? ?: return@FromPlan emptyList()
            val dom = XmlCodec.document(XmlCodec.stripDeclaration(text.text)) ?: throw PgException("2200M", "could not parse XML document")
            val xp = xpath(namespaces)
            val rows = try { xp.compile(path).evaluate(dom, XPathConstants.NODESET) as NodeList } catch (e: XPathExpressionException) { throw PgException(if (PostgresVersion.default.major >= 18) "10608" else SqlState.SYNTAX_ERROR, "invalid XPath expression") }          // 18 reports every invalid XPath as 10608
            val out = ArrayList<Array<Any?>>()
            for (r in 0 until rows.length) {
                ctx.env.tick()
                val node = rows.item(r)
                out += Array(item.columns.size) { i ->
                    val col = item.columns[i]
                    if (col.ordinality) return@Array r + 1
                    val columnPath = paths[i]?.eval(emptyArray(), ctx) as String? ?: col.name
                    val v = value(xp, node, columnPath, types[i], ctx.env.session)
                    val result = v ?: defaults[i]?.eval(emptyArray(), ctx)
                    if (result == null && col.notNull) throw PgException("22004", "null is not allowed in column \"${col.name}\"")
                    result
                }
            }
            out
        }
    }

    private fun xpath(namespaces: Map<String, String>): XPath {
        val xp = XPathFactory.newInstance().newXPath()
        if (namespaces.isNotEmpty()) xp.namespaceContext = object : NamespaceContext {
            override fun getNamespaceURI(p: String): String = namespaces[p] ?: ""
            override fun getPrefix(uri: String): String? = namespaces.entries.firstOrNull { it.value == uri }?.key
            override fun getPrefixes(uri: String): Iterator<String> = namespaces.entries.filter { it.value == uri }.map { it.key }.iterator()
        }
        return xp
    }

    /** The column's value for [node], or null when the path finds nothing. */
    private fun value(xp: XPath, node: Node, path: String, type: PgType, session: Session): Any? {
        val compiled = try { xp.compile(path) } catch (e: XPathExpressionException) { throw PgException(if (PostgresVersion.default.major >= 18) "10608" else "22000", "invalid XPath expression") }
        val found: Any = try { compiled.evaluate(node, XPathConstants.NODESET) as NodeList } catch (e: XPathExpressionException) { compiled.evaluate(node, XPathConstants.STRING) as String }
        val text: String
        if (found is NodeList) {
            if (found.length == 0) return null
            if (found.length > 1) throw PgException("21000", "more than one value returned by column XPath expression")
            val n = found.item(0)
            if (type === Xml) return PgXml(XmlFunctions.serialize(n))
            text = n.textContent ?: ""
        } else {
            text = found as String
            if (type === Xml) return XmlCodec.parseContent(XmlCodec.escape(text))
        }
        return type.parse(text, session)
    }
}
