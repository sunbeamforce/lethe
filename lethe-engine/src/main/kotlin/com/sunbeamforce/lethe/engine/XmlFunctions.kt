// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine

import com.sunbeamforce.lethe.engine.types.*
import org.w3c.dom.Attr
import org.w3c.dom.CDATASection
import org.w3c.dom.Comment
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.w3c.dom.ProcessingInstruction
import org.w3c.dom.Text
import javax.xml.namespace.NamespaceContext
import javax.xml.xpath.XPathConstants
import javax.xml.xpath.XPathFactory

/** The SQL/XML constructors, `xpath` and the well-formedness checks. */
internal object XmlFunctions {
    private fun noFn(name: String, args: List<Bound>): Nothing = throw PgException(SqlState.UNDEFINED_FUNCTION, "function $name(${args.joinToString(", ") { TypeSupport.display(it.type) }}) does not exist")

    /** The XML text for an SQL value: xml as it is, other values as their text escaped (booleans and timestamps in the XML Schema spelling). */
    private fun valueText(v: Any, type: PgType, session: Session): String = when {
        type === Xml -> (v as PgXml).text
        type === Bool -> if (v as Boolean) "true" else "false"
        type === Timestamp -> XmlCodec.escape(type.format(v, session).replace(' ', 'T'))
        else -> XmlCodec.escape(type.format(v, session))
    }

    private fun element(name: String, attrs: List<Pair<String, String>>, content: List<String>): String {
        val sb = StringBuilder("<").append(XmlCodec.escapeName(name))
        for ((n, v) in attrs) sb.append(' ').append(XmlCodec.escapeName(n)).append("=\"").append(v).append('"')
        if (content.isEmpty()) return sb.append("/>").toString()
        sb.append('>'); content.forEach { sb.append(it) }
        return sb.append("</").append(XmlCodec.escapeName(name)).append('>').toString()
    }

    private fun constText(b: Bound): String = (b as? BConst)?.value as? String ?: throw PgException(SqlState.SYNTAX_ERROR, "XML construct needs a constant name")

    fun serialize(n: Node): String = when (n) {
        is Element -> {
            val sb = StringBuilder("<").append(n.tagName)
            val at = n.attributes
            for (i in 0 until at.length) { val a = at.item(i) as Attr; sb.append(' ').append(a.name).append("=\"").append(XmlCodec.escapeAttribute(a.value)).append('"') }
            if (!n.hasChildNodes()) sb.append("/>") else { sb.append('>'); var c = n.firstChild; while (c != null) { sb.append(serialize(c)); c = c.nextSibling }; sb.append("</").append(n.tagName).append('>') }
            sb.toString()
        }
        is CDATASection -> "<![CDATA[" + n.data + "]]>"
        is Text -> XmlCodec.escape(n.data)
        is Comment -> "<!--" + n.data + "-->"
        is ProcessingInstruction -> "<?" + n.target + (if (n.data.isNullOrEmpty()) "" else " " + n.data) + "?>"
        is Attr -> XmlCodec.escape(n.value)
        else -> n.textContent ?: ""
    }

    private fun xpathValues(path: String, xml: PgXml, ns: List<Any?>?): List<String> {
        val doc = XmlCodec.document(XmlCodec.stripDeclaration(xml.text)) ?: throw PgException("2200M", "invalid XML document")
        val xp = XPathFactory.newInstance().newXPath()
        if (ns != null) {
            val map = HashMap<String, String>()
            for (i in 0 until ns.size / 2) map[ns[2 * i] as String] = ns[2 * i + 1] as String
            xp.namespaceContext = object : NamespaceContext {
                override fun getNamespaceURI(p: String): String = map[p] ?: ""
                override fun getPrefix(uri: String): String? = map.entries.firstOrNull { it.value == uri }?.key
                override fun getPrefixes(uri: String): Iterator<String> = map.entries.filter { it.value == uri }.map { it.key }.iterator()
            }
        }
        val compiled = try { xp.compile(path) } catch (e: Exception) { throw PgException(if (PostgresVersion.default.major >= 18) "10608" else "XX000", "invalid XPath expression") }
        return try {
            val nodes = compiled.evaluate(doc, XPathConstants.NODESET) as org.w3c.dom.NodeList
            List(nodes.length) { serialize(nodes.item(it)) }
        } catch (e: Exception) {
            listOf(XmlCodec.escape(compiled.evaluate(doc, XPathConstants.STRING) as String))
        }
    }

    fun call(a: Analyzer, name: String, args: List<Bound>): Bound? {
        fun xmlArg(i: Int) = a.coerce(args[i], Xml)
        return when (name) {
            "xmlparse" -> { val doc = constText(args[0]) == "document"
                BCall(Xml, listOf(a.coerce(args[1], Text)), true, name) { v, _ -> if (doc) XmlCodec.parseDocumentValue(v[0] as String) else XmlCodec.parseContent(v[0] as String) } }
            "xmlserialize" -> BCall(Text, listOf(xmlArg(1)), true, name) { v, _ -> (v[0] as PgXml).text }
            "xmlelement" -> {
                val n = constText(args[0]); val na = (args[1] as BConst).value.toString().toInt()
                val attrs = (0 until na).map { constText(args[2 + 2 * it]) to args[3 + 2 * it] }
                val content = args.drop(2 + 2 * na)
                val bound = attrs.map { it.second } + content
                BCall(Xml, bound, false, name) { v, c ->
                    val at = attrs.mapIndexedNotNull { i, (an, ab) -> v[i]?.let { an to XmlCodec.escapeAttribute(ab.type.let { t -> if (t === Bool) (if (it as Boolean) "true" else "false") else t.format(it, c.env.session) }) } }
                    val parts = content.mapIndexedNotNull { i, cb -> v[na + i]?.let { valueText(it, cb.type, c.env.session) } }
                    PgXml(element(n, at, parts))
                }
            }
            "xmlforest" -> {
                val pairs = (0 until args.size / 2).map { constText(args[2 * it]) to args[2 * it + 1] }
                BCall(Xml, pairs.map { it.second }, false, name) { v, c ->
                    val sb = StringBuilder(); var any = false
                    pairs.forEachIndexed { i, (n, b) -> v[i]?.let { sb.append(element(n, emptyList(), listOf(valueText(it, b.type, c.env.session)))); any = true } }
                    if (any) PgXml(sb.toString()) else null
                }
            }
            "xmlconcat" -> BCall(Xml, args.map { a.coerce(it, Xml) }, false, name) { v, _ ->
                val parts = v.filterNotNull().map { XmlCodec.stripDeclaration((it as PgXml).text) }
                if (parts.isEmpty()) null else PgXml(parts.joinToString(""))
            }
            "xmlcomment" -> { if (args.size != 1) noFn(name, args)
                BCall(Xml, listOf(a.coerce(args[0], Text)), true, name) { v, _ ->
                    val s = v[0] as String
                    if (s.contains("--") || s.endsWith("-")) throw PgException("2200S", "invalid XML comment")
                    PgXml("<!--$s-->") } }
            "xmlpi" -> {
                val n = constText(args[0])
                if (n.equals("xml", true)) throw PgException(if (PostgresVersion.default.major >= 18) "2200T" else SqlState.SYNTAX_ERROR, "invalid XML processing instruction")
                BCall(Xml, args.drop(1).map { a.coerce(it, Text) }, false, name) { v, _ ->
                    val body = v.getOrNull(0) as String?
                    if (body != null && body.contains("?>")) throw PgException("2200T", "invalid XML processing instruction")
                    PgXml(if (body == null) "<?$n?>" else "<?$n ${body.trimStart()}?>")
                }
            }
            "xmlroot" -> BCall(Xml, listOf(xmlArg(0), a.coerce(args[1], Text), a.coerce(args[2], Int4)), false, name) { v, _ ->
                val x = v[0] as PgXml? ?: return@BCall null
                val version = v[1] as String?; val standalone = v[2] as Int
                val body = XmlCodec.stripDeclaration(x.text)
                if ((version == null || version == "1.0") && standalone > 1) return@BCall PgXml(body)
                val attrs = StringBuilder()
                attrs.append(" version=\"").append(version ?: "1.0").append('"')
                when (standalone) { 0 -> attrs.append(" standalone=\"yes\""); 1 -> attrs.append(" standalone=\"no\"") }
                PgXml("<?xml$attrs?>" + body)
            }
            "xml_is_document" -> BCall(Bool, listOf(xmlArg(0)), true, name) { v, _ -> XmlCodec.isDocument((v[0] as PgXml).text) }
            "xml_is_well_formed", "xml_is_well_formed_content" -> { if (args.size != 1) noFn(name, args); BCall(Bool, listOf(a.coerce(args[0], Text)), true, name) { v, _ -> XmlCodec.isContent(v[0] as String) } }
            "xml_is_well_formed_document" -> { if (args.size != 1) noFn(name, args); BCall(Bool, listOf(a.coerce(args[0], Text)), true, name) { v, _ -> XmlCodec.isDocument(v[0] as String) } }
            "xpath" -> { if (args.size !in 2..3) noFn(name, args)
                BCall(ArrayType(Xml), listOf(a.coerce(args[0], Text), xmlArg(1)) + (if (args.size == 3) listOf(a.coerce(args[2], ArrayType(Text))) else emptyList()), true, name) { v, _ ->
                    xpathValues(v[0] as String, v[1] as PgXml, (v.getOrNull(2) as List<*>?)).map { PgXml(it) } } }
            "xmlexists" -> { if (args.size != 2) noFn(name, args)
                BCall(Bool, listOf(a.coerce(args[0], Text), xmlArg(1)), true, name) { v, _ ->
                    val dom = XmlCodec.document(XmlCodec.stripDeclaration((v[1] as PgXml).text)) ?: throw PgException("2200M", "could not parse XML document")
                    val compiled = try { XPathFactory.newInstance().newXPath().compile(v[0] as String) } catch (e: Exception) { throw PgException(if (PostgresVersion.default.major >= 18) "10608" else "XX000", "invalid XPath expression") }
                    try { (compiled.evaluate(dom, XPathConstants.NODESET) as org.w3c.dom.NodeList).length > 0 } catch (e: Exception) { compiled.evaluate(dom, XPathConstants.BOOLEAN) as Boolean }
                } }
            "xpath_exists" -> { if (args.size !in 2..3) noFn(name, args)
                BCall(Bool, listOf(a.coerce(args[0], Text), xmlArg(1)) + (if (args.size == 3) listOf(a.coerce(args[2], ArrayType(Text))) else emptyList()), true, name) { v, _ ->
                    xpathValues(v[0] as String, v[1] as PgXml, (v.getOrNull(2) as List<*>?)).isNotEmpty() } }
            else -> null
        }
    }
}
