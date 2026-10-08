package app.palladium.engine.js.dom

import app.palladium.engine.css.CssParser
import app.palladium.engine.dom.Comment
import app.palladium.engine.dom.Document
import app.palladium.engine.dom.Element
import app.palladium.engine.dom.Node
import app.palladium.engine.dom.Text
import app.palladium.engine.html.Html
import app.palladium.engine.js.*

/** JS wrapper for a DOM node; one wrapper per node (cached in [Node.userData]). */
class NodeObj(proto: JSObject?, val node: Node) : JSObject(proto) {
    override val className get() = "Node"
}

/** Minimal DOM exposed to scripts: document, Node/Element basics, attributes, queries, tree mutation. */
object DomBindings {
    private val VOID = setOf("area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "source", "track", "wbr")
    private val RAW = setOf("script", "style")
    private fun esc(s: String, attr: Boolean) = s.replace("&", "&amp;").replace("\u00a0", "&nbsp;").let { if (attr) it.replace("\"", "&quot;") else it.replace("<", "&lt;").replace(">", "&gt;") }

    fun serialize(n: Node): String = StringBuilder().also { write(n, it) }.toString()
    fun serializeChildren(n: Node): String = StringBuilder().also { sb -> n.children.forEach { write(it, sb) } }.toString()
    private fun write(n: Node, sb: StringBuilder) {
        when (n) {
            is Text -> sb.append(if ((n.parent as? Element)?.localName in RAW) n.data else esc(n.data, false))
            is Comment -> sb.append("<!--").append(n.data).append("-->")
            is Element -> {
                sb.append('<').append(n.localName)
                for ((k, v) in n.attrs) sb.append(' ').append(k).append("=\"").append(esc(v, true)).append('"')
                sb.append('>')
                if (n.localName !in VOID) { n.children.forEach { write(it, sb) }; sb.append("</").append(n.localName).append('>') }
            }
            else -> n.children.forEach { write(it, sb) }
        }
    }

    class Host(val hub: EventHub, val wrap: (Node?) -> Any?) { var readyState = "loading" }

    fun install(r: Realm, doc: Document): Host = with(r) {
        val nodeProto = JSObject(objectProto)
        val elementProto = JSObject(nodeProto)
        val textProto = JSObject(nodeProto)
        val docProto = JSObject(nodeProto)

        fun wrap(n: Node?): Any? {
            if (n == null) return JSNull
            (n.userData as? NodeObj)?.let { return it }
            val proto = when (n) { is Element -> elementProto; is Document -> docProto; else -> textProto }
            return NodeObj(proto, n).also { n.userData = it }
        }
        fun nodeOf(v: Any?): Node = (v as? NodeObj)?.node ?: throw typeError("Argument is not a Node")
        fun self(t: Any?): Node = (t as? NodeObj)?.node ?: throw typeError("Illegal invocation")
        fun el(t: Any?): Element = self(t) as? Element ?: throw typeError("Illegal invocation")
        fun list(l: List<Node>) = newArray(l.map { wrap(it) })
        fun str(v: Any?) = JS.toStringSafe(v)
        fun select(root: Node, q: String): List<Element> {
            val sels = try { CssParser.parseSelectorList(q) } catch (e: Exception) { emptyList() }
            if (sels.isEmpty()) throw makeException(syntaxErrorProto, "'$q' is not a valid selector")
            val all = when (root) { is Element -> root.descendants(); else -> (root as? Document)?.documentElement?.let { sequenceOf(it) + it.descendants() } ?: emptySequence() }
            return all.filter { e -> sels.any { it.matches(e) } }.toList()
        }

        val hub = EventHub(r, ::wrap)
        hub.install()
        hub.installTargetMethods(nodeProto)
        val host = Host(hub, ::wrap)
        ElementApis.install(r, elementProto, { wrap(it) as JSObject }, hub)

        // ---- Node
        getter(nodeProto, "nodeType") { t, _, _ -> self(t).nodeType.toDouble() }
        getter(nodeProto, "nodeName") { t, _, _ -> self(t).nodeName }
        getter(nodeProto, "parentNode") { t, _, _ -> wrap(self(t).parent) }
        getter(nodeProto, "parentElement") { t, _, _ -> wrap(self(t).parent as? Element) }
        getter(nodeProto, "childNodes") { t, _, _ -> list(self(t).children) }
        getter(nodeProto, "firstChild") { t, _, _ -> wrap(self(t).firstChild) }
        getter(nodeProto, "lastChild") { t, _, _ -> wrap(self(t).lastChild) }
        getter(nodeProto, "nextSibling") { t, _, _ -> wrap(self(t).nextSibling) }
        getter(nodeProto, "previousSibling") { t, _, _ -> wrap(self(t).previousSibling) }
        getter(nodeProto, "ownerDocument") { t, _, _ -> wrap(self(t).document) }
        accessor(nodeProto, "textContent", { t, _, _ ->
            when (val n = self(t)) { is Document -> JSNull; is Text -> n.data; is Comment -> n.data; else -> n.textContent }
        }) { t, a, _ ->
            val s = if (JS.isNullish(a.arg(0))) "" else str(a.arg(0))
            when (val n = self(t)) {
                is Text -> { n.data = s; n.document?.mutated(n) }
                is Comment -> { n.data = s; n.document?.mutated(n) }
                else -> { n.children.toList().forEach { n.removeChild(it) }; if (s.isNotEmpty()) n.appendChild((n.document ?: doc).createTextNode(s)) }
            }
            Undefined
        }
        method(nodeProto, "appendChild", 1) { t, a, _ -> self(t).appendChild(nodeOf(a.arg(0))); a.arg(0) }
        method(nodeProto, "removeChild", 1) { t, a, _ -> self(t).removeChild(nodeOf(a.arg(0))); a.arg(0) }
        method(nodeProto, "insertBefore", 2) { t, a, _ -> self(t).insertBefore(nodeOf(a.arg(0)), if (JS.isNullish(a.arg(1))) null else nodeOf(a.arg(1))); a.arg(0) }
        method(nodeProto, "replaceChild", 2) { t, a, _ -> self(t).replaceChild(nodeOf(a.arg(0)), nodeOf(a.arg(1))); a.arg(1) }
        method(nodeProto, "contains", 1) { t, a, _ -> self(t).contains(a.arg(0).let { if (JS.isNullish(it)) null else nodeOf(it) }) }
        method(nodeProto, "hasChildNodes", 0) { t, _, _ -> self(t).children.isNotEmpty() }
        method(nodeProto, "cloneNode", 1) { t, a, _ -> wrap(self(t).cloneNode(JS.toBoolean(a.arg(0)))) }

        // ---- Element
        getter(elementProto, "tagName") { t, _, _ -> el(t).tagName }
        getter(elementProto, "localName") { t, _, _ -> el(t).localName }
        accessor(elementProto, "id", { t, _, _ -> el(t).id }) { t, a, _ -> el(t).id = str(a.arg(0)); Undefined }
        accessor(elementProto, "className", { t, _, _ -> el(t).className }) { t, a, _ -> el(t).setAttribute("class", str(a.arg(0))); Undefined }
        getter(elementProto, "children") { t, _, _ -> list(el(t).childElements) }
        getter(elementProto, "childElementCount") { t, _, _ -> el(t).childElements.size.toDouble() }
        getter(elementProto, "firstElementChild") { t, _, _ -> wrap(el(t).childElements.firstOrNull()) }
        getter(elementProto, "lastElementChild") { t, _, _ -> wrap(el(t).childElements.lastOrNull()) }
        method(elementProto, "getAttribute", 1) { t, a, _ -> el(t).getAttribute(str(a.arg(0))) ?: JSNull }
        method(elementProto, "setAttribute", 2) { t, a, _ -> el(t).setAttribute(str(a.arg(0)), str(a.arg(1))); Undefined }
        method(elementProto, "removeAttribute", 1) { t, a, _ -> el(t).removeAttribute(str(a.arg(0))); Undefined }
        method(elementProto, "hasAttribute", 1) { t, a, _ -> el(t).hasAttribute(str(a.arg(0))) }
        method(elementProto, "getAttributeNames", 0) { t, _, _ -> newArray(el(t).attrs.keys.toList()) }
        accessor(elementProto, "innerHTML", { t, _, _ -> serializeChildren(el(t)) }) { t, a, _ ->
            val e = el(t)
            e.children.toList().forEach { e.removeChild(it) }
            Html.fragment(str(a.arg(0))).forEach { e.appendChild(it) }
            Undefined
        }
        getter(elementProto, "outerHTML") { t, _, _ -> serialize(el(t)) }
        method(elementProto, "querySelector", 1) { t, a, _ -> wrap(select(el(t), str(a.arg(0))).firstOrNull()) }
        method(elementProto, "querySelectorAll", 1) { t, a, _ -> list(select(el(t), str(a.arg(0)))) }
        method(elementProto, "matches", 1) { t, a, _ -> val e = el(t); CssParser.parseSelectorList(str(a.arg(0))).any { it.matches(e) } }
        method(elementProto, "closest", 1) { t, a, _ ->
            val sels = CssParser.parseSelectorList(str(a.arg(0))); var x: Node? = el(t)
            while (x is Element && sels.none { it.matches(x as Element) }) x = x.parent
            wrap(x as? Element)
        }
        method(elementProto, "remove", 0) { t, _, _ -> self(t).let { it.parent?.removeChild(it) }; Undefined }

        // ---- Document
        getter(docProto, "documentElement") { t, _, _ -> wrap((self(t) as Document).documentElement) }
        getter(docProto, "body") { t, _, _ -> wrap((self(t) as Document).body) }
        getter(docProto, "head") { t, _, _ -> wrap((self(t) as Document).head) }
        getter(docProto, "URL") { t, _, _ -> (self(t) as Document).url }
        fun titleEl(d: Document) = d.getElementsByTagName("title").firstOrNull()
        accessor(docProto, "title", { t, _, _ -> (self(t) as Document).let { d -> titleEl(d)?.textContent?.trim()?.replace(Regex("\\s+"), " ") ?: "" } }) { t, a, _ ->
            val d = self(t) as Document
            val te = titleEl(d) ?: d.head?.let { h -> d.createElement("title").also { h.appendChild(it) } }
            te?.let { e -> e.children.toList().forEach { e.removeChild(it) }; e.appendChild(d.createTextNode(str(a.arg(0)))) }
            Undefined
        }
        getter(docProto, "readyState") { _, _, _ -> host.readyState }
        method(docProto, "createEvent", 1) { _, a, _ -> hub.create("", false, false, JS.toStringSafe(a.arg(0)).removeSuffix("s").let { if (it == "Event" || it == "Events") "Event" else it }) }
        method(docProto, "getElementById", 1) { t, a, _ -> wrap((self(t) as Document).getElementById(str(a.arg(0)))) }
        method(docProto, "getElementsByTagName", 1) { t, a, _ -> list((self(t) as Document).getElementsByTagName(str(a.arg(0)))) }
        method(docProto, "createElement", 1) { t, a, _ -> wrap((self(t) as Document).createElement(str(a.arg(0)))) }
        method(docProto, "createTextNode", 1) { t, a, _ -> wrap((self(t) as Document).createTextNode(str(a.arg(0)))) }
        method(docProto, "querySelector", 1) { t, a, _ -> wrap(select(self(t), str(a.arg(0))).firstOrNull()) }
        method(docProto, "querySelectorAll", 1) { t, a, _ -> list(select(self(t), str(a.arg(0)))) }

        global.defineData("document", wrap(doc), PWC)
        global.defineData("window", global, PWC)
        global.defineData("self", global, PWC)
        host
    }
}
