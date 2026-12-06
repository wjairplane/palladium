package app.palladium.engine.js.dom

import app.palladium.engine.dom.Comment
import app.palladium.engine.dom.Document
import app.palladium.engine.dom.DocumentFragment
import app.palladium.engine.dom.DocumentType
import app.palladium.engine.dom.Element
import app.palladium.engine.dom.Node
import app.palladium.engine.dom.Text
import app.palladium.engine.html.Html
import app.palladium.engine.js.*

/**
 * `XMLSerializer` and `DOMParser`. Closure's HTML templates (every Google page) serialize an inert body with `new XMLSerializer().serializeToString(body)`.
 *
 * XMLSerializer follows the DOM Parsing spec's shape for the tree this engine has: an element declares its namespace with `xmlns` when it differs from
 * its parent's (the root always does), attributes are quoted with `"`, text escapes `& < >`, an HTML element without content is `<br />` (void) or
 * `<div></div>`, any other empty element is `<x/>`. There are no namespace prefixes in this DOM, so none are written.
 *
 * DOMParser parses `text/html` with the HTML parser with scripting off (inert document, `noscript` is markup). The XML types (`text/xml`,
 * `application/xml`, `application/xhtml+xml`, `image/svg+xml`) have no XML parser behind them: they go through the HTML parser, so names are lower-cased
 * and malformed XML does not give a `parsererror` document. A script that needs real XML parsing gets approximate results.
 */
object Serialization {
    private val VOID = setOf("area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "source", "track", "wbr")
    private fun esc(s: String, attr: Boolean) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").let { if (attr) it.replace("\"", "&quot;") else it }

    fun toXml(n: Node): String = StringBuilder().also { write(n, it, null) }.toString()

    private fun write(n: Node, sb: StringBuilder, inherited: String?) {
        when (n) {
            is Text -> sb.append(esc(n.data, false))
            is Comment -> sb.append("<!--").append(n.data).append("-->")
            is DocumentType -> sb.append("<!DOCTYPE ").append(n.name).append('>')
            is Element -> {
                sb.append('<').append(n.localName)
                if (n.namespace != inherited) sb.append(" xmlns=\"").append(esc(n.namespace, true)).append('"')
                for ((k, v) in n.attrs) { if (k == "xmlns") continue; sb.append(' ').append(k).append("=\"").append(esc(v, true)).append('"') }
                val kids = n.templateContent ?: n
                if (kids.children.isEmpty()) sb.append(if (n.namespace == Element.HTML_NS) (if (n.localName in VOID) " />" else "></${n.localName}>") else "/>")
                else { sb.append('>'); kids.children.forEach { write(it, sb, n.namespace) }; sb.append("</").append(n.localName).append('>') }
            }
            is Document, is DocumentFragment -> n.children.forEach { write(it, sb, inherited) }
            else -> n.children.forEach { write(it, sb, inherited) }
        }
    }

    fun install(r: Realm, docUrl: String, wrap: (Node?) -> Any?, nodeOf: (Any?) -> Node?) = with(r) {
        val xsProto = JSObject(objectProto)
        ctor("XMLSerializer", 0, xsProto) { _, _, nt -> if (nt == null) throw typeError("Failed to construct 'XMLSerializer': Please use the 'new' operator, this DOM object constructor cannot be called as a function."); JSObject(nt.get("prototype", nt) as? JSObject ?: xsProto) }
        xsProto.defineData(symToStringTag, "XMLSerializer", PC)
        method(xsProto, "serializeToString", 1) { _, a, _ ->
            val n = nodeOf(a.arg(0)) ?: throw typeError("Failed to execute 'serializeToString' on 'XMLSerializer': parameter 1 is not of type 'Node'.")
            toXml(n)
        }
        val dpProto = JSObject(objectProto)
        ctor("DOMParser", 0, dpProto) { _, _, nt -> if (nt == null) throw typeError("Failed to construct 'DOMParser': Please use the 'new' operator, this DOM object constructor cannot be called as a function."); JSObject(nt.get("prototype", nt) as? JSObject ?: dpProto) }
        dpProto.defineData(symToStringTag, "DOMParser", PC)
        method(dpProto, "parseFromString", 2) { _, a, _ ->
            if (a.size < 2) throw typeError("Failed to execute 'parseFromString' on 'DOMParser': 2 arguments required, but only ${a.size} present.")
            val type = JS.toStringSafe(a[1])
            if (type !in setOf("text/html", "text/xml", "application/xml", "application/xhtml+xml", "image/svg+xml"))
                throw typeError("Failed to execute 'parseFromString' on 'DOMParser': The provided value '$type' is not a valid enum value of type DOMParserSupportedType.")
            wrap(Html.parse(JS.toStringSafe(a[0]), docUrl, scripting = false))
        }
    }
}
