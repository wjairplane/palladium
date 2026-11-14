package app.palladium.engine.js.dom

import app.palladium.engine.dom.CustomNames
import app.palladium.engine.dom.Document
import app.palladium.engine.dom.DocumentFragment
import app.palladium.engine.dom.Element
import app.palladium.engine.dom.Node
import app.palladium.engine.dom.ShadowRoot
import app.palladium.engine.dom.Text
import app.palladium.engine.html.Html
import app.palladium.engine.js.*

/**
 * Shadow DOM for scripts: `Element.attachShadow`, `shadowRoot`, the `ShadowRoot` interface, slots (`assignedNodes`, `assignedElements`, `assignedSlot`,
 * the `slot` attribute's property, `slotchange`), `getRootNode({composed})`. The tree structure itself lives in `dom/Dom.kt` ([ShadowRoot]); styles,
 * layout and events are in their own places (see NOTES-shadow.md).
 */
internal class ShadowApis(private val r: Realm, private val doc: Document, private val host: DomBindings.Host, private val wrap: (Node?) -> Any?) {
    private val roots: MutableSet<ShadowRoot> = java.util.Collections.newSetFromMap(java.util.WeakHashMap())
    private var scheduled = false

    fun install(nodeProto: JSObject, elementProto: JSObject, fragProto: JSObject, shadowProto: JSObject, docProto: JSObject, hub: EventHub, select: (Node, String) -> List<Element>, list: (List<Node>) -> Any?) = with(r) {
        fun self(t: Any?): Node = (t as? NodeObj)?.node ?: throw typeError("Illegal invocation")
        fun el(t: Any?): Element = self(t) as? Element ?: throw typeError("Illegal invocation")
        fun root(t: Any?): ShadowRoot = self(t) as? ShadowRoot ?: throw typeError("Illegal invocation")
        fun str(v: Any?) = JS.toStringSafe(v)
        fun bool(o: JSObject?, k: String) = o?.let { JS.toBoolean(it.get(k, it)) } == true

        // ---- getRootNode({composed})
        method(nodeProto, "getRootNode", 0) { t, a, _ ->
            val n = self(t); val composed = bool(a.arg(0) as? JSObject, "composed")
            wrap(if (composed) n.composedRoot() else n.treeRoot())
        }

        // ---- attachShadow / shadowRoot
        val attachable = setOf("article", "aside", "blockquote", "body", "div", "footer", "h1", "h2", "h3", "h4", "h5", "h6", "header", "main", "nav", "p", "section", "span")
        method(elementProto, "attachShadow", 1) { t, a, _ ->
            val e = el(t)
            val init = a.arg(0) as? JSObject ?: throw typeError("Failed to execute 'attachShadow' on 'Element': The provided value is not of type 'ShadowRootInit'.")
            val mode = init.get("mode", init).let { if (it === Undefined) throw typeError("Failed to execute 'attachShadow' on 'Element': Failed to read the 'mode' property from 'ShadowRootInit': Required member is undefined.") else str(it) }
            if (mode != "open" && mode != "closed") throw typeError("Failed to execute 'attachShadow' on 'Element': Failed to read the 'mode' property from 'ShadowRootInit': The provided value '$mode' is not a valid enum value of type ShadowRootMode.")
            if (e.namespace != Element.HTML_NS || !(e.localName in attachable || CustomNames.isValid(e.localName)))
                throw domError("Failed to execute 'attachShadow' on 'Element': This element does not support attachShadow", "NotSupportedError")
            if (e.shadow != null) throw domError("Failed to execute 'attachShadow' on 'Element': Shadow root cannot be created on a host which already hosts a shadow tree.", "NotSupportedError")
            val slotMode = init.get("slotAssignment", init).let { if (it === Undefined) "named" else str(it) }
            val sr = attach(e, mode, bool(init, "delegatesFocus"), slotMode, bool(init, "clonable"), bool(init, "serializable"))
            wrap(sr)
        }
        getter(elementProto, "shadowRoot") { t, _, _ -> el(t).shadow?.takeIf { it.mode == "open" }?.let { wrap(it) } ?: JSNull }

        // ---- ShadowRoot
        val illegal: NativeImpl = { _, _, _ -> throw typeError("Illegal constructor") }
        ctor("ShadowRoot", 0, shadowProto, illegal)
        shadowProto.defineData(symToStringTag, "ShadowRoot", PC)
        getter(shadowProto, "host") { t, _, _ -> wrap(root(t).host) }
        getter(shadowProto, "mode") { t, _, _ -> root(t).mode }
        getter(shadowProto, "delegatesFocus") { t, _, _ -> root(t).delegatesFocus }
        getter(shadowProto, "slotAssignment") { t, _, _ -> root(t).slotAssignment }
        getter(shadowProto, "clonable") { t, _, _ -> root(t).clonable }
        getter(shadowProto, "serializable") { t, _, _ -> root(t).serializable }
        getter(shadowProto, "activeElement") { _, _, _ -> JSNull }   // focus is not tracked per tree
        accessor(shadowProto, "innerHTML", { t, _, _ -> DomBindings.serializeChildren(root(t)) }) { t, a, _ ->
            val sr = root(t)
            sr.children.toList().forEach { sr.removeChild(it) }
            val nodes = Html.fragment(str(a.arg(0)))
            (sr.document ?: doc).batch { nodes.forEach { sr.appendChild(it) } }
            Undefined
        }
        getter(shadowProto, "styleSheets") { t, _, _ -> newArray(root(t).deepStyleElements().map { host.sheetOf(it) }) }
        method(shadowProto, "getHTML", 0) { t, _, _ -> DomBindings.serializeChildren(root(t)) }
        method(shadowProto, "setHTMLUnsafe", 1) { t, a, _ ->
            val sr = root(t); sr.children.toList().forEach { sr.removeChild(it) }
            val nodes = Html.fragment(str(a.arg(0))); (sr.document ?: doc).batch { nodes.forEach { sr.appendChild(it) } }; Undefined
        }

        // ---- slots
        fun slotOf(t: Any?): Element = el(t).takeIf { it.isHtml("slot") } ?: throw typeError("Illegal invocation")
        fun assigned(t: Any?, a: Array<Any?>): List<Node> {
            val s = slotOf(t); val sr = s.treeRoot() as? ShadowRoot ?: return emptyList()
            return if (bool(a.arg(0) as? JSObject, "flatten")) sr.flattenedNodes(s) else sr.assignedNodes(s)
        }
        method(elementProto, "assignedNodes", 0) { t, a, _ -> list(assigned(t, a)) }
        method(elementProto, "assignedElements", 0) { t, a, _ -> list(assigned(t, a).filterIsInstance<Element>()) }
        getter(nodeProto, "assignedSlot") { t, _, _ ->
            val n = self(t)
            if (n !is Element && n !is Text) JSNull
            else n.assignedSlotNode()?.takeIf { (n.parent as? Element)?.shadow?.mode == "open" }?.let { wrap(it) } ?: JSNull
        }
        accessor(elementProto, "slot", { t, _, _ -> el(t).let { e -> if (e.namespace == Element.HTML_NS) e.getAttribute("slot") ?: "" else Undefined } }) { t, a, _ ->
            el(t).let { e -> if (e.namespace == Element.HTML_NS) e.setAttribute("slot", str(a.arg(0))) else (t as JSObject).defineData("slot", a.arg(0), PWEC) }; Undefined
        }
        val named = setOf("slot", "input", "button", "select", "textarea", "form", "meta", "iframe", "fieldset", "output", "object", "map", "param", "img", "a", "embed", "details", "slot")
        if (elementProto.getOwnProperty("name") == null) accessor(elementProto, "name", { t, _, _ -> el(t).let { e -> if (e.namespace == Element.HTML_NS && e.localName in named) e.getAttribute("name") ?: "" else Undefined } }) { t, a, _ ->
            el(t).let { e -> if (e.namespace == Element.HTML_NS && e.localName in named) e.setAttribute("name", str(a.arg(0))) else (t as JSObject).defineData("name", a.arg(0), PWEC) }; Undefined
        }
        // `part` is a token list, read as its string (classList-like writes go through setAttribute)
        accessor(elementProto, "part", { t, _, _ -> el(t).getAttribute("part") ?: "" }) { t, a, _ -> el(t).setAttribute("part", str(a.arg(0))); Undefined }

        // ---- adoptedStyleSheets: one live array per document / shadow root (what Lit assigns, and pushes to); the engine reads the sheets from [ShadowRoot.adopted] / [Document.adopted]
        val arrays = java.util.WeakHashMap<Node, JSArray>()
        fun sync(owner: Node, arr: JSArray) {
            val sheets = arr.dense.filterIsInstance<ConstructedSheet>()
            for (sh in sheets) if (sh.onChange == null) sh.onChange = { doc.sheetsChanged("adopted stylesheet changed") }
            when (owner) { is ShadowRoot -> owner.adopted = sheets; is Document -> owner.adopted = sheets; else -> {} }
            doc.sheetsChanged("adoptedStyleSheets")
        }
        fun checked(v: Any?, where: String): ConstructedSheet = v as? ConstructedSheet ?: throw typeError("Failed to set the 'adoptedStyleSheets' property on '$where': Failed to convert value to 'CSSStyleSheet'.")
        fun arrayOf(owner: Node): JSArray = arrays.getOrPut(owner) {
            val arr = newArray()
            val where = if (owner is Document) "Document" else "ShadowRoot"
            // the mutators tell the engine; `arr[i] = x` and `arr.length = n` are not observed
            for ((name, items) in listOf("push" to true, "pop" to false, "shift" to false, "unshift" to true, "splice" to true, "sort" to false, "reverse" to false, "fill" to true, "copyWithin" to false)) {
                val orig = arrayProto.get(name, arrayProto)
                arr.defineData(name, native(name, 1) { t, a, _ ->
                    if (items) {
                        val from = if (name == "splice") 2 else 0
                        val to = if (name == "fill") minOf(1, a.size) else a.size
                        for (i in from until to) checked(a[i], where)
                    }
                    val res = call(orig, t, a); sync(owner, arr); res
                }, PWC)
            }
            arr
        }
        fun owner(t: Any?): Node = self(t)
        for (proto in listOf(shadowProto, docProto)) accessor(proto, "adoptedStyleSheets", { t, _, _ -> arrayOf(owner(t)) }) { t, a, _ ->
            val o = owner(t); val where = if (o is Document) "Document" else "ShadowRoot"
            val items = ArrayList<Any?>(); vm.iterate(a.arg(0)) { items.add(checked(it, where)); true }
            val arr = arrayOf(o); arr.dense.clear(); arr.dense.addAll(items); sync(o, arr)
            Undefined
        }

        // ---- slotchange: after DOM changes, the assignments of every shadow root are worked out again and slots whose nodes changed get the event
        doc.shadowListener = { _ -> if (!scheduled) { scheduled = true; later { scheduled = false; fireSlotChanges(hub) } } }
        Unit
    }

    /** Make [e] a shadow host (the checks are the caller's). */
    fun attach(e: Element, mode: String, delegatesFocus: Boolean, slotAssignment: String, clonable: Boolean, serializable: Boolean): ShadowRoot {
        val sr = ShadowRoot(e, mode, delegatesFocus, slotAssignment, clonable, serializable)
        sr.document = e.document ?: doc
        e.shadow = sr
        roots.add(sr)
        (e.document ?: doc).shadowAttached(e)
        return sr
    }

    /** Roots the parser made (declarative shadow DOM) are known here too. */
    fun adopt(sr: ShadowRoot) { roots.add(sr) }

    private fun later(job: () -> Unit) {
        if (Realm.currentOrNull() === r) r.enqueueMicrotask(job) else host.layout.post(job)
    }

    private fun fireSlotChanges(hub: EventHub) {
        for (sr in roots.toList()) {
            val before = sr.lastSlotted
            val now = sr.assignmentSnapshot()
            sr.lastSlotted = now
            val changed = ArrayList<Element>()
            for ((slot, nodes) in now) {
                val old = before?.get(slot) ?: emptyList()
                if (old.size != nodes.size || old.indices.any { old[it] !== nodes[it] }) changed.add(slot)
            }
            for (slot in changed) {
                if (!slot.isConnected) continue
                val ev = hub.create("slotchange", bubbles = true, cancelable = false)
                (wrap(slot) as? JSObject)?.let { t -> r.isolate { hub.dispatch(t, ev) } }
            }
        }
    }
}

/** `<style>` and stylesheet `<link>` elements directly in this shadow tree (nested shadow trees are their own). */
internal fun ShadowRoot.deepStyleElements(): List<Element> {
    val out = ArrayList<Element>()
    fun go(n: Node) { for (c in n.children) if (c is Element) { if (c.isHtml("style") || (c.isHtml("link") && (c.getAttribute("rel") ?: "").lowercase().split(' ').contains("stylesheet"))) out.add(c); go(c) } }
    go(this)
    return out
}
