package app.palladium.engine.js.dom

import app.palladium.engine.browser.Forms
import app.palladium.engine.css.CssParser
import app.palladium.engine.css.Scan
import app.palladium.engine.dom.Comment
import app.palladium.engine.dom.Document
import app.palladium.engine.dom.DocumentFragment
import app.palladium.engine.dom.Element
import app.palladium.engine.dom.Node
import app.palladium.engine.dom.ShadowRoot
import app.palladium.engine.dom.Text
import app.palladium.engine.html.Html
import app.palladium.engine.layout.UrlUtil
import app.palladium.engine.js.*

/** JS wrapper for a DOM node; one wrapper per node (cached in [Node.userData]). */
class NodeObj(proto: JSObject?, val node: Node) : JSObject(proto) {
    override val className get() = "Node"
}

/** Minimal DOM exposed to scripts: document, Node/Element basics, attributes, queries, tree mutation. */
private val RAW_TEXT_CONTEXTS = setOf("script", "style", "xmp", "iframe", "noembed", "noframes", "noscript", "plaintext")

object DomBindings {
    private val VOID = setOf("area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "source", "track", "wbr")
    private val RAW = setOf("script", "style")
    private fun esc(s: String, attr: Boolean) = s.replace("&", "&amp;").replace("\u00a0", "&nbsp;").let { if (attr) it.replace("\"", "&quot;") else it.replace("<", "&lt;").replace(">", "&gt;") }

    fun serialize(n: Node): String = StringBuilder().also { write(n, it) }.toString()
    fun serializeChildren(n: Node): String = StringBuilder().also { sb -> ((n as? Element)?.templateContent ?: n).children.forEach { write(it, sb) } }.toString()
    private fun write(n: Node, sb: StringBuilder) {
        when (n) {
            is Text -> sb.append(if ((n.parent as? Element)?.localName in RAW) n.data else esc(n.data, false))
            is Comment -> sb.append("<!--").append(n.data).append("-->")
            is Element -> {
                sb.append('<').append(n.localName)
                for ((k, v) in n.attrs) sb.append(' ').append(k).append("=\"").append(esc(v, true)).append('"')
                sb.append('>')
                if (n.localName !in VOID) { (n.templateContent ?: n).children.forEach { write(it, sb) }; sb.append("</").append(n.localName).append('>') }
            }
            else -> n.children.forEach { write(it, sb) }
        }
    }

    /** What the page knows about `<img>` downloads, for `complete`, `naturalWidth`/`naturalHeight` and `currentSrc`. */
    interface ImageApi {
        fun currentSrc(e: Element): String
        fun complete(e: Element): Boolean
        fun natural(e: Element): Pair<Double, Double>
    }
    private val NoImages = object : ImageApi {
        override fun currentSrc(e: Element) = e.getAttribute("src")?.trim()?.takeIf { it.isNotEmpty() }?.let { UrlUtil.resolve(e.document?.url ?: "", it) } ?: ""
        override fun complete(e: Element) = true
        override fun natural(e: Element) = 0.0 to 0.0
    }

    class Host(val hub: EventHub, val wrap: (Node?) -> Any?, val layout: ScriptLayout = NoLayout) {
        /** Inside a frame: the frame's WindowProxy (what `window`, `self` and `document.defaultView` give). */
        @JvmField var windowSelf: (() -> Any?)? = null
        var readyState = "loading"; var currentScript: Element? = null
        var log: (String) -> Unit = {}
        /** A script submitted a form / clicked a control whose default action the tab performs (see Page.onSubmit, onActivate). */
        var submitForm: (Element, Element?) -> Unit = { _, _ -> }
        var activate: (Element) -> Unit = {}
        var docUrl: () -> String = { "about:blank" }
        /** document.write from a parser script inserted these `<script>`s (already in the tree, marked started): the runner runs them next. */
        var onWrite: (List<Element>) -> Unit = {}
        /** The CSSStyleSheet object of a `<style>` or `<link rel=stylesheet>` (see ElementApis). */
        var sheetOf: (Element) -> Any? = { JSNull }
        /** Layout geometry for this realm's scripts (see [ScriptLayout]). */
        val geo = GeoCache(layout)
        var rects: DomRects? = null
        var images: ImageApi = NoImages
        /** True for a frame's document: `document.open()`/`write()`/`close()` after load replace its content (ad scripts fill the blank frame they made this way). */
        var rewritable = false
        /** The browsing contexts of this document's iframes (`contentWindow`, `contentDocument`); set by the page. */
        var frames: FrameBridge? = null
    }

    fun install(r: Realm, doc: Document, layout: ScriptLayout = NoLayout): Host = with(r) {
        val nodeProto = JSObject(objectProto)
        val elementProto = JSObject(nodeProto)
        val textProto = JSObject(nodeProto)
        val docProto = JSObject(nodeProto)
        val fragProto = JSObject(nodeProto)
        val shadowProto = JSObject(fragProto)

        fun wrap(n: Node?): Any? {
            if (n == null) return JSNull
            (n.userData as? NodeObj)?.let { return it }
            val proto = when (n) { is Element -> elementProto; is Document -> docProto; is ShadowRoot -> shadowProto; is DocumentFragment -> fragProto; else -> textProto }
            return NodeObj(proto, n).also { n.userData = it }
        }
        fun nodeOf(v: Any?): Node = (v as? NodeObj)?.node ?: throw typeError("Argument is not a Node")
        fun self(t: Any?): Node = (t as? NodeObj)?.node ?: throw typeError("Illegal invocation")
        fun el(t: Any?): Element = self(t) as? Element ?: throw typeError("Illegal invocation")
        fun list(l: List<Node>) = newArray(l.map { wrap(it) })
        fun str(v: Any?) = JS.toStringSafe(v)
        /** The parsed selector list, or a SyntaxError for text that isn't one (an ad script asks `matches('@media ...')`). */
        fun selectors(q: String) = (try { CssParser.parseSelectorList(q) } catch (e: Exception) { emptyList() }).ifEmpty { throw makeException(syntaxErrorProto, "'$q' is not a valid selector") }
        fun select(root: Node, q: String): List<Element> {
            val sels = selectors(q)
            val all = when (root) { is Element -> root.descendants(); is DocumentFragment -> root.children.asSequence().filterIsInstance<Element>().flatMap { sequenceOf(it) + it.descendants() }; else -> (root as? Document)?.documentElement?.let { sequenceOf(it) + it.descendants() } ?: emptySequence() }
            return all.filter { e -> sels.any { it.matches(e) } }.toList()
        }

        val ce = CustomElementsImpl(r, doc, elementProto, ::wrap)
        val hub = EventHub(r, ::wrap)
        hub.install()
        hub.installTargetMethods(nodeProto)
        // Object.prototype.toString says what a node is, as on the web: Vue's reactive() leaves "HTMLElement" alone but wraps a plain "Object" in a Proxy (which getComputedStyle then refuses)
        val tagNames = HashMap<String, String>()   // img -> HTMLImageElement, filled below with the interface list
        getter(nodeProto, symToStringTag) { t, _, _ -> when (val n = (t as? NodeObj)?.node) { is Element -> if (n.namespace == Element.HTML_NS) (tagNames[n.localName] ?: "HTMLElement") else if (n.namespace == Element.SVG_NS) "SVGElement" else "Element"; is Text -> "Text"; is Comment -> "Comment"; is Document -> "HTMLDocument"; is DocumentFragment -> "DocumentFragment"; else -> Undefined } }
        val host = Host(hub, ::wrap, layout)
        ElementApis.install(r, elementProto, { wrap(it) as JSObject }, hub, host)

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
        fun insert(parent: Node, n: Node, ref: Node?) {
            if (n is DocumentFragment) doc.batch { n.children.toList().forEach { parent.insertBefore(it, ref) } } else parent.insertBefore(n, ref)
        }
        method(nodeProto, "appendChild", 1) { t, a, _ -> insert(self(t), nodeOf(a.arg(0)), null); a.arg(0) }
        method(nodeProto, "removeChild", 1) { t, a, _ -> self(t).removeChild(nodeOf(a.arg(0))); a.arg(0) }
        method(nodeProto, "insertBefore", 2) { t, a, _ -> insert(self(t), nodeOf(a.arg(0)), if (JS.isNullish(a.arg(1))) null else nodeOf(a.arg(1))); a.arg(0) }
        // the old child goes first, then the new one is inserted where it was (the DOM's order: custom element reactions see it that way)
        method(nodeProto, "replaceChild", 2) { t, a, _ ->
            val old = nodeOf(a.arg(1)); val n = nodeOf(a.arg(0)); var ref = old.nextSibling; if (ref === n) ref = n.nextSibling
            doc.batch { self(t).removeChild(old); insert(self(t), n, ref) }; a.arg(1)
        }
        method(nodeProto, "contains", 1) { t, a, _ -> self(t).contains(a.arg(0).let { if (JS.isNullish(it)) null else nodeOf(it) }) }
        // Node.compareDocumentPosition (DOM Standard): a bit mask of where `other` is relative to this node
        method(nodeProto, "compareDocumentPosition", 1) { t, a, _ ->
            val me = self(t); val o = a.arg(0).let { if (JS.isNullish(it)) throw typeError("Failed to execute 'compareDocumentPosition' on 'Node': parameter 1 is not of type 'Node'.") else nodeOf(it) }
            if (me === o) return@method 0.0
            fun chain(n: Node): List<Node> { val l = ArrayList<Node>(); var c: Node? = n; while (c != null) { l.add(c); c = c.parent }; l.reverse(); return l }
            val a1 = chain(me); val b1 = chain(o)
            if (a1[0] !== b1[0]) return@method (1 or 32 or (if (System.identityHashCode(a1[0]) < System.identityHashCode(b1[0])) 4 else 2)).toDouble()   // disconnected: a consistent but arbitrary order
            var i = 0; while (i < a1.size && i < b1.size && a1[i] === b1[i]) i++
            if (i == b1.size) return@method (8 or 2).toDouble()   // other is an ancestor: it contains this and precedes it
            if (i == a1.size) return@method (16 or 4).toDouble()  // other is a descendant
            (if (b1[i].indexIn(b1[i - 1]) < a1[i].indexIn(a1[i - 1])) 2 else 4).toDouble()
        }
        method(nodeProto, "isSameNode", 1) { t, a, _ -> a.arg(0).let { !JS.isNullish(it) && nodeOf(it) === self(t) } }
        // structural equality (DOM spec "equals"): same type and name, same data or attributes (any order), pairwise-equal children
        fun equalNodes(x: Node, y: Node): Boolean {
            if (x === y) return true
            if (x.nodeType != y.nodeType || x.nodeName != y.nodeName) return false
            if (x is Text && y is Text && x.data != y.data) return false
            if (x is Comment && y is Comment && x.data != y.data) return false
            if (x is Element && y is Element && (x.namespace != y.namespace || x.attrs != y.attrs)) return false
            return x.children.size == y.children.size && x.children.indices.all { equalNodes(x.children[it], y.children[it]) }
        }
        method(nodeProto, "isEqualNode", 1) { t, a, _ -> a.arg(0).let { !JS.isNullish(it) && equalNodes(self(t), nodeOf(it)) } }
        method(nodeProto, "hasChildNodes", 0) { t, _, _ -> self(t).children.isNotEmpty() }
        method(nodeProto, "cloneNode", 1) { t, a, _ -> val c = self(t).cloneNode(JS.toBoolean(a.arg(0))); ce.upgradeTree(c); wrap(c) }
        getter(nodeProto, "isConnected") { t, _, _ -> self(t).isConnected }

        // ---- CharacterData (Text, Comment): what clocks and counters write to; each change bumps the document version (redraw)
        fun dataOf(n: Node): String? = when (n) { is Text -> n.data; is Comment -> n.data; else -> null }
        fun setData(n: Node, s: String) { when (n) { is Text -> n.data = s; is Comment -> n.data = s; else -> return }; n.document?.mutated(n) }
        fun text(v: Any?) = if (JS.isNullish(v)) "" else str(v)
        accessor(nodeProto, "nodeValue", { t, _, _ -> dataOf(self(t)) ?: JSNull }) { t, a, _ -> setData(self(t), text(a.arg(0))); Undefined }
        accessor(textProto, "data", { t, _, _ -> dataOf(self(t)) ?: "" }) { t, a, _ -> setData(self(t), text(a.arg(0))); Undefined }
        getter(textProto, "length") { t, _, _ -> (dataOf(self(t)) ?: "").length.toDouble() }
        getter(textProto, "wholeText") { t, _, _ -> dataOf(self(t)) ?: "" }
        fun span(d: String, a: Array<Any?>): IntRange {
            val off = JS.toNumber(a.arg(0)).let { if (it.isNaN()) 0 else it.toInt() }
            if (off < 0 || off > d.length) throw makeException(rangeErrorProto, "The offset $off is larger than the data's length (${d.length})")
            val cnt = JS.toNumber(a.arg(1)).let { if (it.isNaN()) 0.0 else it }
            return off until minOf(d.length.toDouble(), off + maxOf(cnt, 0.0)).toInt()
        }
        method(textProto, "substringData", 2) { t, a, _ -> val d = dataOf(self(t)) ?: ""; d.substring(span(d, a)) }
        method(textProto, "appendData", 1) { t, a, _ -> val n = self(t); setData(n, (dataOf(n) ?: "") + str(a.arg(0))); Undefined }
        method(textProto, "insertData", 2) { t, a, _ -> val n = self(t); val d = dataOf(n) ?: ""; val r = span(d, arrayOf(a.arg(0), 0.0)); setData(n, d.substring(0, r.first) + str(a.arg(1)) + d.substring(r.first)); Undefined }
        method(textProto, "deleteData", 2) { t, a, _ -> val n = self(t); val d = dataOf(n) ?: ""; setData(n, d.removeRange(span(d, a))); Undefined }
        method(textProto, "replaceData", 3) { t, a, _ -> val n = self(t); val d = dataOf(n) ?: ""; setData(n, d.replaceRange(span(d, a), str(a.arg(2)))); Undefined }

        // ---- ChildNode / ParentNode: arguments are nodes or strings (made into Text), fragments contribute their children
        fun nodesOf(ctx: Node, a: Array<Any?>): List<Node> = a.flatMap { x ->
            val n = (x as? NodeObj)?.node ?: (ctx.document ?: doc).createTextNode(str(x))
            if (n is DocumentFragment) n.children.toList() else listOf(n)
        }
        fun viableNext(n: Node, ns: List<Node>): Node? { var x = n.nextSibling; while (x != null && x in ns) x = x.nextSibling; return x }
        method(nodeProto, "before", 0) { t, a, _ ->
            val n = self(t); val p = n.parent ?: return@method Undefined; val ns = nodesOf(n, a)
            var prev = n.previousSibling; while (prev != null && prev in ns) prev = prev.previousSibling
            ns.forEach { it.parent?.removeChild(it) }
            val ref = if (prev == null) p.firstChild else prev.nextSibling
            doc.batch { ns.forEach { p.insertBefore(it, ref) } }; Undefined
        }
        method(nodeProto, "after", 0) { t, a, _ ->
            val n = self(t); val p = n.parent ?: return@method Undefined; val ns = nodesOf(n, a); val ref = viableNext(n, ns)
            ns.forEach { it.parent?.removeChild(it) }; doc.batch { ns.forEach { p.insertBefore(it, ref) } }; Undefined
        }
        method(nodeProto, "replaceWith", 0) { t, a, _ ->
            val n = self(t); val p = n.parent ?: return@method Undefined; val ns = nodesOf(n, a); val ref = viableNext(n, ns)
            ns.forEach { if (it !== n) it.parent?.removeChild(it) }
            if (n !in ns) p.removeChild(n)
            doc.batch { ns.forEach { p.insertBefore(it, ref) } }; Undefined
        }
        method(nodeProto, "replaceChildren", 0) { t, a, _ ->
            val n = self(t); val ns = nodesOf(n, a)
            ns.forEach { it.parent?.removeChild(it) }
            n.children.toList().forEach { n.removeChild(it) }
            doc.batch { ns.forEach { n.appendChild(it) } }; Undefined
        }

        // ---- Element
        getter(elementProto, "tagName") { t, _, _ -> el(t).tagName }
        getter(elementProto, "namespaceURI") { t, _, _ -> el(t).namespace }
        // a control's live state (what the user typed or ticked), as `checked` and `value` read and write it; elsewhere a plain property as on the web
        accessor(elementProto, "checked", { t, _, _ -> el(t).let { e -> if (e.isHtml("input")) Forms.isChecked(e) else Undefined } }) { t, a, _ ->
            el(t).let { e -> if (e.isHtml("input")) e.checked = JS.toBoolean(a.arg(0)) else (t as JSObject).defineData("checked", a.arg(0), PWEC) }; Undefined
        }
        accessor(elementProto, "value", { t, _, _ -> el(t).let { e -> if (e.isHtml("input", "textarea", "select")) Forms.value(e) else if (e.isHtml("option")) Forms.optionValue(e) else Undefined } }) { t, a, _ ->
            el(t).let { e ->
                when {
                    e.isHtml("input", "textarea") -> e.formValue = str(a.arg(0))
                    e.isHtml("select") -> { val v = str(a.arg(0)); e.selectedIndex = Forms.options(e).indexOfFirst { Forms.optionValue(it) == v }; e.document?.mutated(e) }   // no match: nothing selected (-1)
                    e.isHtml("option") -> e.setAttribute("value", str(a.arg(0)))
                    else -> (t as JSObject).defineData("value", a.arg(0), PWEC)
                }
            }; Undefined
        }
        // <select> and <option>: the option list and which ones are chosen (React's select handling reads `options` and writes `selected`)
        getter(elementProto, "options") { t, _, _ -> el(t).let { e -> if (e.isHtml("select")) list(Forms.options(e)) else Undefined } }
        getter(elementProto, "selectedOptions") { t, _, _ -> el(t).let { e -> if (e.isHtml("select")) list(Forms.selectedOptions(e)) else Undefined } }
        accessor(elementProto, "selectedIndex", { t, _, _ -> el(t).let { e -> if (e.isHtml("select")) Forms.selectedOptions(e).firstOrNull()?.let { Forms.options(e).indexOf(it).toDouble() } ?: -1.0 else Undefined } }) { t, a, _ ->
            el(t).let { e -> if (e.isHtml("select")) { e.selectedIndex = JS.toNumber(a.arg(0)).let { if (it.isNaN()) -1 else it.toInt() }; e.document?.mutated(e) } else (t as JSObject).defineData("selectedIndex", a.arg(0), PWEC) }; Undefined
        }
        accessor(elementProto, "selected", { t, _, _ ->
            el(t).let { e -> if (e.isHtml("option")) Forms.selectOf(e)?.let { s -> Forms.selectedOptions(s).any { it === e } } ?: e.hasAttribute("selected") else Undefined } }) { t, a, _ ->
            el(t).let { e ->
                if (e.isHtml("option")) {
                    val on = JS.toBoolean(a.arg(0)); val s = Forms.selectOf(e)
                    if (s == null) e.checked = on
                    else if (s.hasAttribute("multiple")) e.checked = on
                    else if (on) s.selectedIndex = Forms.options(s).indexOf(e)
                    else if (Forms.selectedOptions(s).any { it === e }) s.selectedIndex = -1
                    e.document?.mutated(e)
                } else (t as JSObject).defineData("selected", a.arg(0), PWEC)
            }; Undefined
        }
        accessor(elementProto, "defaultSelected", { t, _, _ -> el(t).let { e -> if (e.isHtml("option")) e.hasAttribute("selected") else Undefined } }) { t, a, _ ->
            el(t).let { e -> if (e.isHtml("option")) { if (JS.toBoolean(a.arg(0))) e.setAttribute("selected", "") else e.removeAttribute("selected") } else (t as JSObject).defineData("defaultSelected", a.arg(0), PWEC) }; Undefined
        }
        accessor(elementProto, "multiple", { t, _, _ -> el(t).let { e -> if (e.isHtml("select", "input")) e.hasAttribute("multiple") else Undefined } }) { t, a, _ ->
            el(t).let { e -> if (e.isHtml("select", "input")) { if (JS.toBoolean(a.arg(0))) e.setAttribute("multiple", "") else e.removeAttribute("multiple") } else (t as JSObject).defineData("multiple", a.arg(0), PWEC) }; Undefined
        }
        getter(elementProto, "localName") { t, _, _ -> el(t).localName }
        accessor(elementProto, "id", { t, _, _ -> el(t).id }) { t, a, _ -> el(t).id = str(a.arg(0)); Undefined }
        accessor(elementProto, "className", { t, _, _ -> el(t).className }) { t, a, _ -> el(t).setAttribute("class", str(a.arg(0))); Undefined }
        getter(elementProto, "children") { t, _, _ -> list(el(t).childElements) }
        getter(elementProto, "childElementCount") { t, _, _ -> el(t).childElements.size.toDouble() }
        getter(elementProto, "firstElementChild") { t, _, _ -> wrap(el(t).childElements.firstOrNull()) }
        getter(elementProto, "lastElementChild") { t, _, _ -> wrap(el(t).childElements.lastOrNull()) }
        fun sibling(n: Node, step: Int): Element? { val p = n.parent ?: return null; var i = p.children.indexOf(n) + step; while (i in p.children.indices) { (p.children[i] as? Element)?.let { return it }; i += step }; return null }
        getter(nodeProto, "nextElementSibling") { t, _, _ -> wrap(sibling(self(t), 1)) }
        getter(nodeProto, "previousElementSibling") { t, _, _ -> wrap(sibling(self(t), -1)) }
        // URL-valued attributes read back resolved against the document (a.href is what `new URL(a.href)` and navigation code use)
        fun urlAttr(name: String, tags: Set<String>) = accessor(elementProto, name, { t, _, _ ->
            val e = el(t)
            if (e.localName !in tags || e.namespace != Element.HTML_NS) Undefined
            else e.getAttribute(name)?.let { v -> UrlUtil.resolve((e.document ?: doc).url, v.trim()) } ?: ""
        }) { t, a, _ -> val e = el(t); if (e.localName in tags) e.setAttribute(name, str(a.arg(0))); Undefined }
        urlAttr("href", setOf("a", "area", "link", "base"))
        urlAttr("src", setOf("img", "script", "iframe", "frame", "embed", "video", "audio", "source", "track", "input"))
        // a.protocol / host / hostname / port / pathname / search / hash / origin: the parts of the resolved href (what `a.href = url; a.origin` code reads;
        // Sourcepoint's consent loader builds its script path from `a.origin`). "" with no (valid) href; hash, search and pathname can be set.
        fun anchorUri(e: Element): java.net.URI? = e.getAttribute("href")?.let { v -> try { java.net.URI(UrlUtil.resolve((e.document ?: doc).url, v.trim())).takeIf { it.scheme != null } } catch (x: Exception) { null } }
        fun anchorPart(name: String, get: (java.net.URI) -> String, set: ((Element, java.net.URI, String) -> Unit)? = null) = accessor(elementProto, name, { t, _, _ ->
            val e = el(t)
            if (!e.isHtml("a", "area")) Undefined else anchorUri(e)?.let(get) ?: if (name == "protocol") ":" else ""
        }) { t, a, _ -> val e = el(t); if (e.isHtml("a", "area")) { anchorUri(e)?.let { u -> set?.invoke(e, u, str(a.arg(0))) } } else (t as JSObject).defineData(name, a.arg(0), PWEC); Undefined }
        fun rebuilt(u: java.net.URI, path: String? = null, query: String? = null, frag: String? = null) = buildString {
            append(u.scheme).append(':'); if (u.rawAuthority != null) append("//").append(u.rawAuthority)
            append(path ?: u.rawPath ?: ""); (query ?: u.rawQuery)?.takeIf { it.isNotEmpty() }?.let { append('?').append(it) }; (frag ?: u.rawFragment)?.takeIf { it.isNotEmpty() }?.let { append('#').append(it) }
        }
        anchorPart("protocol", { it.scheme + ":" })
        anchorPart("host", { it.rawAuthority?.substringAfter('@') ?: "" })
        anchorPart("hostname", { it.host ?: "" })
        anchorPart("port", { u -> u.port.let { if (it < 0) "" else it.toString() } })
        anchorPart("origin", { u -> if (u.host != null) "${u.scheme}://${u.rawAuthority?.substringAfter('@')}" else "null" })
        anchorPart("pathname", { u -> u.rawPath.let { if (it.isNullOrEmpty() && u.host != null) "/" else it ?: "" } }) { e, u, v -> e.setAttribute("href", rebuilt(u, path = if (v.startsWith("/")) v else "/$v")) }
        anchorPart("search", { u -> u.rawQuery?.takeIf { it.isNotEmpty() }?.let { "?$it" } ?: "" }) { e, u, v -> e.setAttribute("href", rebuilt(u, query = v.removePrefix("?"))) }
        anchorPart("hash", { u -> u.rawFragment?.takeIf { it.isNotEmpty() }?.let { "#$it" } ?: "" }) { e, u, v -> e.setAttribute("href", rebuilt(u, frag = v.removePrefix("#"))) }
        // <script> (and a few other elements') reflected properties; elsewhere they read as undefined, as on the web
        fun flag(name: String, tags: Set<String>, get: (Element) -> Boolean = { it.hasAttribute(name) }, set: (Element, Boolean) -> Unit = { e, v -> if (v) e.setAttribute(name, "") else e.removeAttribute(name) }) =
            accessor(elementProto, if (name == "nomodule") "noModule" else name, { t, _, _ -> el(t).let { e -> if (e.localName in tags) get(e) else Undefined } }) { t, a, _ -> el(t).let { e -> if (e.localName in tags) set(e, JS.toBoolean(a.arg(0))) else (t as JSObject).defineData(name, a.arg(0), PWEC) }; Undefined }
        flag("async", setOf("script"), { e -> (e.forceAsync && !e.parserInserted) || e.hasAttribute("async") }) { e, v -> e.forceAsync = false; if (v) e.setAttribute("async", "") else e.removeAttribute("async") }
        flag("defer", setOf("script")); flag("nomodule", setOf("script"))
        fun reflect(name: String, tags: Set<String>, attr: String = name.lowercase()) = accessor(elementProto, name, { t, _, _ -> el(t).let { e -> if (e.localName in tags) e.getAttribute(attr) ?: "" else Undefined } }) { t, a, _ ->
            el(t).let { e -> if (e.localName in tags) e.setAttribute(attr, str(a.arg(0))) else (t as JSObject).defineData(name, a.arg(0), PWEC) }; Undefined
        }
        // HTMLElement's own reflected strings: "" when absent (scripts call string methods on them: mobile Wikipedia reads
        // document.documentElement.lang.indexOf(...)); dir only keeps its known values
        fun htmlString(name: String, get: (String?) -> String = { it ?: "" }) = accessor(elementProto, name, { t, _, _ -> el(t).let { e -> if (e.namespace == Element.HTML_NS) get(e.getAttribute(name)) else Undefined } }) { t, a, _ ->
            el(t).let { e -> if (e.namespace == Element.HTML_NS) e.setAttribute(name, str(a.arg(0))) else (t as JSObject).defineData(name, a.arg(0), PWEC) }; Undefined
        }
        htmlString("lang"); htmlString("title"); htmlString("dir") { v -> v?.lowercase()?.takeIf { it == "ltr" || it == "rtl" || it == "auto" } ?: "" }
        reflect("charset", setOf("script")); reflect("crossOrigin", setOf("script", "link", "img", "video", "audio")); reflect("integrity", setOf("script", "link"))
        reflect("rel", setOf("link", "a", "area")); reflect("media", setOf("link", "style", "source")); reflect("as", setOf("link"))
        // <img>: the state of its download (`complete` is how React's hydration tells that an image loaded before its listeners were there)
        // and the strings the page sets to change what it shows; other elements read them as undefined, as on the web
        reflect("srcset", setOf("img", "source")); reflect("sizes", setOf("img", "source")); reflect("alt", setOf("img", "area", "input"))
        reflect("loading", setOf("img", "iframe")); reflect("decoding", setOf("img")); reflect("fetchPriority", setOf("img", "link", "script"), "fetchpriority"); reflect("referrerPolicy", setOf("img", "a", "area", "link", "script", "iframe"), "referrerpolicy")
        fun imgGet(name: String, get: (Element) -> Any?) = accessor(elementProto, name, { t, _, _ -> el(t).let { e -> if (e.isHtml("img")) get(e) else Undefined } }) { t, _, _ -> if (el(t).isHtml("img")) Undefined else { (t as JSObject).defineData(name, Undefined, PWEC); Undefined } }
        imgGet("complete") { e -> host.images.complete(e) }
        imgGet("naturalWidth") { e -> Math.floor(host.images.natural(e).first) }
        imgGet("naturalHeight") { e -> Math.floor(host.images.natural(e).second) }
        imgGet("currentSrc") { e -> host.images.currentSrc(e) }
        // width/height: the attribute if it has one, else the image's own size; set, they write the attribute
        for (dim in listOf("width", "height")) accessor(elementProto, dim, { t, _, _ ->
            val e = el(t)
            if (e.isHtml("iframe", "frame", "embed", "object", "canvas")) (e.getAttribute(dim) ?: "") else if (!e.isHtml("img", "video")) Undefined else (e.getAttribute(dim)?.let { Scan.leadingNumber(it)?.toDoubleOrNull() } ?: if (e.isHtml("video")) 0.0 else host.images.natural(e).let { if (dim == "width") it.first else it.second }).let { Math.floor(it) }
        }) { t, a, _ -> val e = el(t); if (e.isHtml("iframe", "frame", "embed", "object", "canvas")) e.setAttribute(dim, str(a.arg(0))) else if (e.isHtml("img", "video")) e.setAttribute(dim, JS.toNumber(a.arg(0)).let { if (it.isNaN() || it < 0) 0 else it.toLong() }.toString()) else (t as JSObject).defineData(dim, a.arg(0), PWEC); Undefined }
        val typed = setOf("script", "link", "style", "source", "ol", "a", "embed", "object")
        accessor(elementProto, "type", { t, _, _ ->
            val e = el(t)
            when (e.localName) { "input" -> (e.getAttribute("type") ?: "text").lowercase(); "button" -> (e.getAttribute("type") ?: "submit").lowercase(); "textarea" -> "textarea"
                "select" -> if (e.hasAttribute("multiple")) "select-multiple" else "select-one"; in typed -> e.getAttribute("type") ?: ""; else -> Undefined }
        }) { t, a, _ -> val e = el(t); if (e.localName in typed || e.localName == "input" || e.localName == "button") e.setAttribute("type", str(a.arg(0))) else (t as JSObject).defineData("type", a.arg(0), PWEC); Undefined }
        accessor(elementProto, "text", { t, _, _ -> el(t).let { e -> if (e.localName in setOf("script", "a", "option", "title")) e.textContent else Undefined } }) { t, a, _ ->
            val e = el(t)
            if (e.localName in setOf("script", "a", "option", "title")) { e.children.toList().forEach { e.removeChild(it) }; text(a.arg(0)).let { v -> if (v.isNotEmpty()) e.appendChild((e.document ?: doc).createTextNode(v)) } }
            else (t as JSObject).defineData("text", a.arg(0), PWEC)
            Undefined
        }
        // el.hidden: reflects the attribute ("until-found" collapses like hidden; mobile Wikipedia's sections use it)
        accessor(elementProto, "hidden", { t, _, _ -> el(t).getAttribute("hidden")?.let { if (it.lowercase() == "until-found") "until-found" else true } ?: false }) { t, a, _ ->
            val e = el(t); val v = a.arg(0)
            if (v is String && v.lowercase() == "until-found") e.setAttribute("hidden", "until-found") else if (JS.toBoolean(v)) e.setAttribute("hidden", "") else e.removeAttribute("hidden")
            Undefined
        }
        // <dialog>: `open` reflects the attribute; show() and showModal() open it (a modal one is fixed and centred by the UA sheet), close() shuts it and fires `close`
        fun dlg(t: Any?): Element = el(t).takeIf { it.isHtml("dialog") } ?: throw typeError("Illegal invocation")
        accessor(elementProto, "open", { t, _, _ -> el(t).let { e -> if (e.isHtml("dialog", "details")) e.hasAttribute("open") else Undefined } }) { t, a, _ ->
            el(t).let { e -> if (e.isHtml("dialog", "details")) { if (JS.toBoolean(a.arg(0))) e.setAttribute("open", "") else e.removeAttribute("open") } else (t as JSObject).defineData("open", a.arg(0), PWEC) }; Undefined
        }
        method(elementProto, "show", 0) { t, _, _ -> dlg(t).setAttribute("open", ""); Undefined }
        method(elementProto, "showModal", 0) { t, _, _ ->
            val e = dlg(t); if (e.hasAttribute("open")) throw domError("Failed to execute 'showModal' on 'HTMLDialogElement': The element already has an 'open' attribute.", "InvalidStateError")
            if (!e.isConnected) throw domError("Failed to execute 'showModal' on 'HTMLDialogElement': The element is not in a document.", "InvalidStateError")
            e.setAttribute("data-pd-modal", ""); e.setAttribute("open", ""); Undefined
        }
        method(elementProto, "close", 0) { t, a, _ ->
            val e = dlg(t)
            if (e.hasAttribute("open")) {
                if (a.arg(0) !== Undefined) (t as JSObject).defineData("returnValue", str(a.arg(0)), PWEC)
                e.removeAttribute("open"); e.removeAttribute("data-pd-modal")
                hub.dispatch(wrap(e) as JSObject, hub.create("close", false, false))
            }
            Undefined
        }
        // element.attributes: an array of Attr-like objects (name, value, ...) with length, item and getNamedItem; a snapshot, not a live NamedNodeMap
        val attrProto = JSObject(objectProto)
        class AttrObj(val owner: Element, val key: String) : JSObject(attrProto)
        fun attr(t: Any?) = t as? AttrObj ?: throw typeError("Illegal invocation")
        for (n in listOf("name", "localName", "nodeName")) getter(attrProto, n) { t, _, _ -> attr(t).key }
        accessor(attrProto, "value", { t, _, _ -> attr(t).owner.getAttribute(attr(t).key) ?: "" }) { t, a, _ -> attr(t).owner.setAttribute(attr(t).key, str(a.arg(0))); Undefined }
        accessor(attrProto, "nodeValue", { t, _, _ -> attr(t).owner.getAttribute(attr(t).key) ?: "" }) { t, a, _ -> attr(t).owner.setAttribute(attr(t).key, str(a.arg(0))); Undefined }
        getter(attrProto, "ownerElement") { t, _, _ -> wrap(attr(t).owner) }
        getter(attrProto, "namespaceURI") { _, _, _ -> JSNull }
        getter(attrProto, "prefix") { _, _, _ -> JSNull }
        getter(attrProto, "specified") { _, _, _ -> true }
        attrProto.defineData(symToStringTag, "Attr", PC)
        val itemFn = native("item", 1) { t, a, _ -> (t as? JSArray)?.getIndex(JS.toNumber(a.arg(0)).toInt()) ?: JSNull }
        val namedFn = native("getNamedItem", 1) { t, a, _ -> val k = str(a.arg(0)).lowercase(); (t as? JSArray)?.let { arr -> (0 until arr.length.toInt()).map { arr.getIndex(it) }.firstOrNull { (it as? AttrObj)?.key == k } } ?: JSNull }
        getter(elementProto, "attributes") { t, _, _ ->
            val e = el(t)
            newArray(e.attrs.keys.map { AttrObj(e, it) }).also { it.defineData("item", itemFn, PWC); it.defineData("getNamedItem", namedFn, PWC) }
        }
        reflect("httpEquiv", setOf("meta"), "http-equiv")
        method(elementProto, "getAttribute", 1) { t, a, _ -> el(t).getAttribute(str(a.arg(0))) ?: JSNull }
        method(elementProto, "setAttribute", 2) { t, a, _ -> el(t).setAttribute(str(a.arg(0)), str(a.arg(1))); Undefined }
        method(elementProto, "removeAttribute", 1) { t, a, _ -> el(t).removeAttribute(str(a.arg(0))); Undefined }
        method(elementProto, "hasAttribute", 1) { t, a, _ -> el(t).hasAttribute(str(a.arg(0))) }
        method(elementProto, "hasAttributes", 0) { t, _, _ -> el(t).attrs.isNotEmpty() }
        method(elementProto, "toggleAttribute", 1) { t, a, _ ->
            val e = el(t); val n = str(a.arg(0)); val has = e.hasAttribute(n)
            val want = if (a.arg(1) === Undefined) !has else JS.toBoolean(a.arg(1))
            if (want && !has) e.setAttribute(n, "") else if (!want && has) e.removeAttribute(n)
            want
        }
        // the namespaced forms treat the local name as the attribute's name (no attribute here lives in a namespace)
        method(elementProto, "getAttributeNS", 2) { t, a, _ -> el(t).getAttribute(str(a.arg(1)).substringAfter(':')) ?: JSNull }
        method(elementProto, "setAttributeNS", 3) { t, a, _ -> el(t).setAttribute(str(a.arg(1)), str(a.arg(2))); Undefined }
        method(elementProto, "removeAttributeNS", 2) { t, a, _ -> el(t).removeAttribute(str(a.arg(1)).substringAfter(':')); Undefined }
        method(elementProto, "hasAttributeNS", 2) { t, a, _ -> el(t).hasAttribute(str(a.arg(1)).substringAfter(':')) }
        method(elementProto, "getAttributeNames", 0) { t, _, _ -> newArray(el(t).attrs.keys.toList()) }
        accessor(elementProto, "innerHTML", { t, _, _ -> serializeChildren(el(t)) }) { t, a, _ ->
            val e = el(t)
            val tgt: Node = e.templateContent ?: e   // a template's innerHTML is its content's
            tgt.children.toList().forEach { tgt.removeChild(it) }
            val src = str(a.arg(0))
            // the fragment is parsed for the element's own kind: a script's, style's or noscript's content is text, not markup (`<` in code), a textarea's or title's text has character references
            if (e.namespace == Element.HTML_NS && e.localName in RAW_TEXT_CONTEXTS) { if (src.isNotEmpty()) e.appendChild((e.document ?: doc).createTextNode(src)) }
            else if (e.namespace == Element.HTML_NS && (e.localName == "textarea" || e.localName == "title")) Html.rcdataText(src, e.localName).let { if (it.isNotEmpty()) e.appendChild((e.document ?: doc).createTextNode(it)) }
            else { val nodes = if (e.templateContent != null || e.isHtml("tr", "tbody", "thead", "tfoot", "table", "colgroup")) Html.templateFragment(src) else Html.fragment(src); (e.document ?: doc).batch { nodes.forEach { tgt.appendChild(it) } } }
            Undefined
        }
        accessor(elementProto, "outerHTML", { t, _, _ -> serialize(el(t)) }) { t, a, _ ->
            val e = el(t); val p = e.parent ?: return@accessor Undefined
            val nodes = Html.fragment(str(a.arg(0)))
            val ref = e.nextSibling
            doc.batch { p.removeChild(e); nodes.forEach { p.insertBefore(it, ref) } }; Undefined
        }
        // innerText: read as the text content (no rendering-aware whitespace); written, line breaks become <br>
        accessor(elementProto, "innerText", { t, _, _ -> el(t).textContent }) { t, a, _ ->
            val e = el(t); val d = e.document ?: doc
            e.children.toList().forEach { e.removeChild(it) }
            text(a.arg(0)).split("\r\n", "\n", "\r").forEachIndexed { i, line -> if (i > 0) e.appendChild(d.createElement("br")); if (line.isNotEmpty()) e.appendChild(d.createTextNode(line)) }
            Undefined
        }
        fun insertAdjacent(e: Element, where: Any?, nodes: List<Node>): Boolean {
            val p = e.parent
            when (str(where).lowercase()) {
                "beforebegin" -> { if (p == null || p is Document) return false; nodes.forEach { p.insertBefore(it, e) } }
                "afterbegin" -> { val first = e.firstChild; nodes.forEach { e.insertBefore(it, first) } }
                "beforeend" -> nodes.forEach { e.appendChild(it) }
                "afterend" -> { if (p == null || p is Document) return false; val next = e.nextSibling; nodes.forEach { p.insertBefore(it, next) } }
                else -> throw makeException(syntaxErrorProto, "'${str(where)}' is not a valid position")
            }
            return true
        }
        method(elementProto, "insertAdjacentHTML", 2) { t, a, _ -> val nodes = Html.fragment(str(a.arg(1))); doc.batch { insertAdjacent(el(t), a.arg(0), nodes) }; Undefined }
        method(elementProto, "insertAdjacentText", 2) { t, a, _ -> val e = el(t); insertAdjacent(e, a.arg(0), listOf((e.document ?: doc).createTextNode(str(a.arg(1))))); Undefined }
        method(elementProto, "insertAdjacentElement", 2) { t, a, _ -> val n = nodeOf(a.arg(1)) as? Element ?: throw typeError("Argument is not an Element"); if (insertAdjacent(el(t), a.arg(0), listOf(n))) a.arg(1) else JSNull }
        method(elementProto, "getElementsByClassName", 1) { t, a, _ -> val want = str(a.arg(0)).split(' ').filter { it.isNotEmpty() }; list(el(t).descendants().filter { e -> want.isNotEmpty() && want.all { it in e.classList } }.toList()) }
        method(elementProto, "getElementsByTagName", 1) { t, a, _ -> val n = str(a.arg(0)).lowercase(); list(el(t).descendants().filter { n == "*" || it.localName == n }.toList()) }
        method(elementProto, "querySelector", 1) { t, a, _ -> wrap(select(el(t), str(a.arg(0))).firstOrNull()) }
        method(elementProto, "querySelectorAll", 1) { t, a, _ -> list(select(el(t), str(a.arg(0)))) }
        method(elementProto, "matches", 1) { t, a, _ -> val e = el(t); selectors(str(a.arg(0))).any { it.matches(e) } }
        method(elementProto, "closest", 1) { t, a, _ ->
            val sels = selectors(str(a.arg(0))); var x: Node? = el(t)
            while (x is Element && sels.none { it.matches(x as Element) }) x = x.parent
            wrap(x as? Element)
        }
        method(nodeProto, "remove", 0) { t, _, _ -> self(t).let { it.parent?.removeChild(it) }; Undefined }

        // ---- DocumentFragment (a ParentNode) and <template>
        fun frag(t: Any?): DocumentFragment = self(t) as? DocumentFragment ?: throw typeError("Illegal invocation")
        getter(fragProto, "children") { t, _, _ -> list(frag(t).children.filterIsInstance<Element>()) }
        getter(fragProto, "childElementCount") { t, _, _ -> frag(t).children.count { it is Element }.toDouble() }
        getter(fragProto, "firstElementChild") { t, _, _ -> wrap(frag(t).children.firstOrNull { it is Element }) }
        getter(fragProto, "lastElementChild") { t, _, _ -> wrap(frag(t).children.lastOrNull { it is Element }) }
        method(fragProto, "querySelector", 1) { t, a, _ -> wrap(select(frag(t), str(a.arg(0))).firstOrNull()) }
        method(fragProto, "querySelectorAll", 1) { t, a, _ -> list(select(frag(t), str(a.arg(0)))) }
        method(fragProto, "getElementById", 1) { t, a, _ -> val id = str(a.arg(0)); wrap(frag(t).children.asSequence().filterIsInstance<Element>().flatMap { sequenceOf(it) + it.descendants() }.firstOrNull { it.id == id }) }
        for (n in listOf("append", "prepend")) fragProto.defineData(n, elementProto.get(n, elementProto), PWC)
        val shadow = ShadowApis(r, doc, host, ::wrap)
        shadow.install(nodeProto, elementProto, fragProto, shadowProto, docProto, hub, ::select, ::list)
        doc.documentElement?.let { root -> (sequenceOf(root) + root.deepDescendants()).forEach { e -> e.shadow?.let { shadow.adopt(it) } } }   // roots made by the parser (declarative shadow DOM)
        // template.content: the fragment the parser (and innerHTML) filled; other elements read undefined, as on the web
        accessor(elementProto, "content", { t, _, _ -> el(t).let { e -> e.templateContent?.let { wrap(it) } ?: if (e.isHtml("meta")) e.getAttribute("content") ?: "" else Undefined } }) { t, a, _ ->
            el(t).let { e -> if (e.isHtml("meta")) e.setAttribute("content", str(a.arg(0))) else (t as JSObject).defineData("content", a.arg(0), PWEC) }; Undefined
        }

        // ---- Document
        getter(docProto, "documentElement") { t, _, _ -> wrap((self(t) as Document).documentElement) }
        getter(docProto, "body") { t, _, _ -> wrap((self(t) as Document).body) }
        getter(docProto, "head") { t, _, _ -> wrap((self(t) as Document).head) }
        getter(docProto, "URL") { t, _, _ -> (self(t) as Document).url }
        fun titleEl(d: Document) = d.getElementsByTagName("title").firstOrNull()
        accessor(docProto, "title", { t, _, _ -> (self(t) as Document).let { d -> titleEl(d)?.textContent?.trim()?.let { app.palladium.engine.css.Scan.collapseWs(it) } ?: "" } }) { t, a, _ ->
            val d = self(t) as Document
            val te = titleEl(d) ?: d.head?.let { h -> d.createElement("title").also { h.appendChild(it) } }
            te?.let { e -> e.children.toList().forEach { e.removeChild(it) }; e.appendChild(d.createTextNode(str(a.arg(0)))) }
            Undefined
        }
        fun collect(d: Node, f: (Element) -> Boolean): List<Element> = (d as? Document)?.documentElement?.let { r -> (sequenceOf(r) + r.descendants()).filter(f).toList() } ?: emptyList()
        getter(docProto, "currentScript") { _, _, _ -> wrap(host.currentScript) }
        getter(docProto, "documentURI") { t, _, _ -> (self(t) as Document).url }
        getter(docProto, "baseURI") { t, _, _ -> (self(t) as Document).url }
        getter(docProto, "domain") { t, _, _ -> try { java.net.URI((self(t) as Document).url).host ?: "" } catch (e: Exception) { "" } }
        getter(docProto, "characterSet") { _, _, _ -> "UTF-8" }
        getter(docProto, "charset") { _, _, _ -> "UTF-8" }
        getter(docProto, "contentType") { _, _, _ -> "text/html" }
        getter(docProto, "compatMode") { t, _, _ -> if ((self(t) as Document).quirks) "BackCompat" else "CSS1Compat" }
        getter(docProto, "hidden") { _, _, _ -> false }
        getter(docProto, "visibilityState") { _, _, _ -> "visible" }
        getter(docProto, "defaultView") { _, _, _ -> host.windowSelf?.invoke() ?: global }
        getter(docProto, "scrollingElement") { t, _, _ -> (self(t) as Document).let { d -> wrap(if (d.quirks) d.body ?: d.documentElement else d.documentElement) } }
        GeometryApis.installDocument(r, docProto, host) { wrap(it) }
        Traversal.install(r, docProto, ::wrap) { (it as? NodeObj)?.node }
        Serialization.install(r, doc.url, ::wrap) { (it as? NodeObj)?.node }
        getter(docProto, "activeElement") { t, _, _ -> val d = self(t) as Document; val f = d.focusedElement
            val root = f?.treeRoot(); wrap(if (f != null && root === d) f else if (f != null && root is ShadowRoot && root.host.treeRoot() === d) root.host else d.body) }
        method(docProto, "hasFocus", 0) { _, _, _ -> true }
        getter(docProto, "forms") { t, _, _ -> list(collect(self(t)) { it.isHtml("form") }) }
        getter(docProto, "images") { t, _, _ -> list(collect(self(t)) { it.isHtml("img") }) }
        getter(docProto, "links") { t, _, _ -> list(collect(self(t)) { it.isHtml("a", "area") && it.hasAttribute("href") }) }
        getter(docProto, "styleSheets") { t, _, _ -> newArray(collect(self(t)) { it.isHtml("style") || (it.isHtml("link") && (it.getAttribute("rel") ?: "").lowercase().split(' ').contains("stylesheet")) }.map { host.sheetOf(it) }) }
        getter(docProto, "scripts") { t, _, _ -> list(collect(self(t)) { it.isHtml("script") }) }
        method(docProto, "hasFocus", 0) { _, _, _ -> true }
        method(docProto, "createDocumentFragment", 0) { t, _, _ -> wrap(DocumentFragment().also { it.document = self(t) as Document }) }
        method(docProto, "createComment", 1) { t, a, _ -> wrap(Comment(str(a.arg(0))).also { it.document = self(t) as Document }) }
        method(docProto, "getElementsByClassName", 1) { t, a, _ -> val want = str(a.arg(0)).split(' ').filter { it.isNotEmpty() }; list(collect(self(t)) { e -> want.isNotEmpty() && want.all { it in e.classList } }) }
        method(docProto, "getElementsByName", 1) { t, a, _ -> list(collect(self(t)) { it.getAttribute("name") == str(a.arg(0)) }) }
        // Only while a parser script runs (the whole document is parsed before scripts run here, so this is the common case of
        // a script writing markup after itself): the markup goes in right after that script, and `<script>`s in it run next, as
        // parser scripts. Anywhere else it does nothing: after load it would wipe the page, and browsers ignore it from async scripts.
        var writeBuf: StringBuilder? = null
        fun openDoc() { writeBuf = StringBuilder(); doc.children.toList().forEach { doc.removeChild(it) }; host.readyState = "loading" }
        fun write(t: Any?, a: Array<Any?>) {
            val cs = host.currentScript
            if ((cs == null || !cs.parserInserted || host.readyState != "loading") && host.rewritable && self(t) === doc) { if (writeBuf == null) openDoc(); writeBuf!!.append(a.joinToString("") { str(it) }); return }
            if (cs == null || !cs.parserInserted || host.readyState != "loading") { host.log("document.write ignored (only supported from a parser script while loading)"); return }
            val parent = cs.parent ?: return
            val ref = cs.nextSibling
            val written = ArrayList<Element>()
            Html.fragment(a.joinToString("") { str(it) }).forEach { n ->
                if (n is Element) (sequenceOf(n) + n.descendants()).forEach { if (it.isHtml("script")) { it.parserInserted = true; written.add(it) } }
                parent.insertBefore(n, ref)
            }
            if (written.isNotEmpty()) host.onWrite(written)
        }
        method(docProto, "open", 0) { t, _, _ -> if (host.rewritable && self(t) === doc) openDoc(); t }
        // closing parses what was written; its scripts run as the nodes go in (the page's insertion hook), in order
        method(docProto, "close", 0) { t, _, _ ->
            val buf = writeBuf
            if (buf != null && self(t) === doc) {
                writeBuf = null
                val tmp = Html.parse(buf.toString(), doc.url)
                doc.batch { for (c in tmp.children.toList()) { tmp.removeChild(c); doc.appendChild(c) } }
                host.readyState = "complete"
            }
            Undefined
        }
        method(docProto, "write", 1) { t, a, _ -> write(t, a); Undefined }
        method(docProto, "writeln", 1) { t, a, _ -> write(t, arrayOf<Any?>(*a, "\n")); Undefined }
        getter(docProto, "readyState") { _, _, _ -> host.readyState }
        // document.implementation: inert documents (jQuery parses HTML strings in one); their scripts never run
        val impl = JSObject(objectProto)
        method(impl, "createHTMLDocument", 1) { _, a, _ ->
            val d = Html.parse("<!doctype html><html><head></head><body></body></html>", doc.url)
            if (a.arg(0) !== Undefined) d.head?.appendChild(d.createElement("title").also { it.appendChild(d.createTextNode(str(a.arg(0)))) })
            wrap(d)
        }
        method(impl, "hasFeature", 0) { _, _, _ -> true }
        getter(docProto, "implementation") { _, _, _ -> impl }
        method(docProto, "createEvent", 1) { _, a, _ -> hub.create("", false, false, JS.toStringSafe(a.arg(0)).removeSuffix("s").let { if (it == "Event" || it == "Events") "Event" else it }) }
        method(docProto, "getElementById", 1) { t, a, _ -> wrap((self(t) as Document).getElementById(str(a.arg(0)))) }
        method(docProto, "getElementsByTagName", 1) { t, a, _ -> list((self(t) as Document).getElementsByTagName(str(a.arg(0)))) }
        method(docProto, "createElement", 1) { t, a, _ -> val d = self(t) as Document; val name = str(a.arg(0)); (if (d === doc) ce.createElement(name) else null) ?: wrap(d.createElement(name)) }
        // the node is the page's own: there is one document, so importing is cloning and adopting is detaching
        method(docProto, "importNode", 1) { _, a, _ -> val c = nodeOf(a.arg(0)).cloneNode(JS.toBoolean(a.arg(1))); ce.upgradeTree(c); wrap(c) }
        method(docProto, "adoptNode", 1) { _, a, _ -> val n = nodeOf(a.arg(0)); n.parent?.removeChild(n); wrap(n) }
        // an element in a namespace (Vue and Codex build SVG icons with it); HTML names fold to lower case, others keep theirs
        method(docProto, "createElementNS", 2) { t, a, _ ->
            val d = self(t) as Document; val ns = a.arg(0).let { if (JS.isNullish(it)) Element.HTML_NS else str(it) }; val q = str(a.arg(1)).substringAfter(':')
            if (ns == Element.HTML_NS && d === doc) ce.createElement(q) ?: wrap(d.createElement(q))
            else wrap(if (ns == Element.HTML_NS) d.createElement(q) else Element(q, ns).also { it.document = d })
        }
        method(docProto, "createTextNode", 1) { t, a, _ -> wrap((self(t) as Document).createTextNode(str(a.arg(0)))) }
        method(docProto, "querySelector", 1) { t, a, _ -> wrap(select(self(t), str(a.arg(0))).firstOrNull()) }
        method(docProto, "querySelectorAll", 1) { t, a, _ -> list(select(self(t), str(a.arg(0)))) }

        // interface objects, for `x instanceof Node`, `Node.ELEMENT_NODE`, `HTMLElement.prototype`: all elements share one prototype here
        val illegal: NativeImpl = { _, _, _ -> throw typeError("Illegal constructor") }
        val nodeCtor = ctor("Node", 0, nodeProto, illegal)
        for ((k, v) in listOf("ELEMENT_NODE" to 1, "ATTRIBUTE_NODE" to 2, "TEXT_NODE" to 3, "CDATA_SECTION_NODE" to 4, "PROCESSING_INSTRUCTION_NODE" to 7, "COMMENT_NODE" to 8,
                "DOCUMENT_NODE" to 9, "DOCUMENT_TYPE_NODE" to 10, "DOCUMENT_FRAGMENT_NODE" to 11, "DOCUMENT_POSITION_DISCONNECTED" to 1, "DOCUMENT_POSITION_PRECEDING" to 2,
                "DOCUMENT_POSITION_FOLLOWING" to 4, "DOCUMENT_POSITION_CONTAINS" to 8, "DOCUMENT_POSITION_CONTAINED_BY" to 16)) { nodeCtor.defineData(k, v.toDouble(), 0); nodeProto.defineData(k, v.toDouble(), 0) }
        ce.install()   // Element, HTMLElement (constructible by custom element classes), customElements
        // specific element interfaces share that prototype; `instanceof` checks the tag (React: `x instanceof win.HTMLIFrameElement`)
        for ((n, tags) in listOf("HTMLIFrameElement" to setOf("iframe"), "HTMLInputElement" to setOf("input"), "HTMLAnchorElement" to setOf("a"), "HTMLDivElement" to setOf("div"),
                "HTMLImageElement" to setOf("img"), "HTMLScriptElement" to setOf("script"), "HTMLFormElement" to setOf("form"), "HTMLButtonElement" to setOf("button"),
                "HTMLSelectElement" to setOf("select"), "HTMLTextAreaElement" to setOf("textarea"), "HTMLLinkElement" to setOf("link"), "HTMLStyleElement" to setOf("style"),
                "HTMLCanvasElement" to setOf("canvas"), "HTMLVideoElement" to setOf("video"), "HTMLAudioElement" to setOf("audio"), "HTMLMediaElement" to setOf("video", "audio"),
                "HTMLSpanElement" to setOf("span"), "HTMLBodyElement" to setOf("body"), "HTMLTemplateElement" to setOf("template"), "HTMLOptionElement" to setOf("option"),
                "HTMLLabelElement" to setOf("label"), "HTMLParagraphElement" to setOf("p"), "HTMLHeadingElement" to setOf("h1", "h2", "h3", "h4", "h5", "h6"),
                "HTMLMetaElement" to setOf("meta"), "HTMLHeadElement" to setOf("head"), "HTMLHtmlElement" to setOf("html"), "HTMLTitleElement" to setOf("title"), "HTMLBaseElement" to setOf("base"),
                "HTMLUListElement" to setOf("ul"), "HTMLOListElement" to setOf("ol"), "HTMLLIElement" to setOf("li"), "HTMLTableElement" to setOf("table"), "HTMLTableRowElement" to setOf("tr"),
                "HTMLTableCellElement" to setOf("td", "th"), "HTMLTableSectionElement" to setOf("tbody", "thead", "tfoot"), "HTMLTableCaptionElement" to setOf("caption"), "HTMLPreElement" to setOf("pre"),
                "HTMLBRElement" to setOf("br"), "HTMLHRElement" to setOf("hr"), "HTMLObjectElement" to setOf("object"), "HTMLEmbedElement" to setOf("embed"), "HTMLSourceElement" to setOf("source"),
                "HTMLPictureElement" to setOf("picture"), "HTMLDialogElement" to setOf("dialog"), "HTMLDetailsElement" to setOf("details"), "HTMLSlotElement" to setOf("slot"),
                "HTMLOptGroupElement" to setOf("optgroup"), "HTMLFieldSetElement" to setOf("fieldset"), "HTMLLegendElement" to setOf("legend"), "HTMLProgressElement" to setOf("progress"),
                "HTMLMeterElement" to setOf("meter"), "HTMLTrackElement" to setOf("track"), "HTMLQuoteElement" to setOf("blockquote", "q"), "HTMLDataElement" to setOf("data"),
                "HTMLTimeElement" to setOf("time"), "HTMLMapElement" to setOf("map"), "HTMLAreaElement" to setOf("area"), "HTMLOutputElement" to setOf("output"), "HTMLDataListElement" to setOf("datalist"))) {
            for (tg in tags) tagNames.putIfAbsent(tg, n)
            val c = nativeCtor(n, 0, illegal); c.defineData("prototype", elementProto, 0)
            c.defineData(symHasInstance, native("[Symbol.hasInstance]", 1) { _, a, _ -> ((a.arg(0) as? NodeObj)?.node as? Element)?.let { it.namespace == Element.HTML_NS && it.localName in tags } ?: false }, 0)
            global.defineData(n, c, PWC)
        }
        global.defineData("SVGElement", nativeCtor("SVGElement", 0, illegal).also { c -> c.defineData("prototype", elementProto, 0)
            c.defineData(symHasInstance, native("[Symbol.hasInstance]", 1) { _, a, _ -> ((a.arg(0) as? NodeObj)?.node as? Element)?.namespace == Element.SVG_NS }, 0) }, PWC)
        for (n in listOf("CharacterData", "Comment")) ctor(n, 0, textProto, illegal)
        // the interface exists (`x instanceof DocumentType`, `DocumentType.prototype.remove`) though no document has a doctype node here
        global.defineData("DocumentType", nativeCtor("DocumentType", 0, illegal).also { c -> c.defineData("prototype", JSObject(nodeProto), 0); c.defineData(symHasInstance, native("[Symbol.hasInstance]", 1) { _, _, _ -> false }, 0) }, PWC)
        ctor("Text", 0, textProto) { _, a, _ -> wrap(doc.createTextNode(if (a.arg(0) === Undefined) "" else str(a.arg(0)))) }
        ctor("DocumentFragment", 0, fragProto) { _, _, _ -> wrap(DocumentFragment().also { it.document = doc }) }
        for (n in listOf("Document", "HTMLDocument")) ctor(n, 0, docProto, illegal)

        global.defineData("document", wrap(doc), PWC)
        global.defineData("window", global, PWC)
        global.defineData("self", global, PWC)
        host
    }
}
