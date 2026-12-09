// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Sunbeamforce Limited
package com.sunbeamforce.lethe.engine.types

import org.w3c.dom.Document
import org.xml.sax.ErrorHandler
import org.xml.sax.InputSource
import org.xml.sax.SAXParseException
import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/** An `xml` value: well-formed XML text (a document, or content such as text with several elements). */
internal data class PgXml(val text: String) {
    override fun toString() = text
}

/** Parsing and checking of XML text with the JDK's own parser (no DOCTYPE and no external entities, which also closes the usual XML attacks). */
internal object XmlCodec {
    private val declaration = Regex("^\\s*<\\?xml[ \\t\\r\\n][^?]*\\?>\\s*")

    public fun stripDeclaration(s: String): String = declaration.replaceFirst(s, "")

    private fun parseDocument(s: String, namespaceAware: Boolean): Document {
        val f = DocumentBuilderFactory.newInstance()
        f.isNamespaceAware = namespaceAware
        f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        f.isExpandEntityReferences = false
        val b = f.newDocumentBuilder()
        b.setErrorHandler(object : ErrorHandler {
            override fun warning(e: SAXParseException) {}
            override fun error(e: SAXParseException) { throw e }
            override fun fatalError(e: SAXParseException) { throw e }
        })
        return b.parse(InputSource(StringReader(s)))
    }

    /** The parsed document, for XPath: namespace prefixes must be declared (the `xml` type itself does not check them). */
    public fun document(s: String): Document? = try { parseDocument(s, true) } catch (e: Exception) { null }

    private fun wellFormed(s: String): Boolean = try { parseDocument(s, false); true } catch (e: Exception) { false }
    public fun isDocument(s: String) = wellFormed(stripDeclaration(s))
    public fun isContent(s: String) = wellFormed("<x>" + stripDeclaration(s) + "</x>")

    /** The value for `xmlparse(content ...)` and the `xml` input function. */
    public fun parseContent(s: String): PgXml {
        if (!isContent(s)) throw PgException("2200N", "invalid XML content")
        return PgXml(stripDeclaration(s))
    }

    public fun parseDocumentValue(s: String): PgXml {
        if (!isDocument(s)) throw PgException("2200M", "invalid XML document")
        return PgXml(stripDeclaration(s))
    }

    public fun escape(s: String): String = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\r", "&#x0d;")
    public fun escapeAttribute(s: String): String = escape(s).replace("\"", "&quot;")

    /** An SQL identifier or name as an XML name: characters not allowed in one become `_xHHHH_`. */
    public fun escapeName(n: String): String {
        val sb = StringBuilder()
        n.codePoints().toArray().forEachIndexed { i, cp ->
            val ok = if (i == 0) Character.isLetter(cp) || cp == '_'.code || cp == ':'.code else Character.isLetterOrDigit(cp) || cp == '_'.code || cp == ':'.code || cp == '.'.code || cp == '-'.code
            if (ok) sb.appendCodePoint(cp) else sb.append("_x%04X_".format(cp))
        }
        return sb.toString()
    }
}

internal object Xml : PgType(142, "xml", -1) {
    override fun parse(input: String, session: Session): Any = XmlCodec.parseContent(input)
    override fun format(value: Any, session: Session) = (value as PgXml).text
    override fun encode(value: Any): ByteArray = (value as PgXml).text.toByteArray(Charsets.UTF_8)
    override fun decode(bytes: ByteArray): Any = PgXml(String(bytes, Charsets.UTF_8))
}
