package app.palladium.engine.dom

abstract class Node {
    var parent: Node? = null
    val children = ArrayList<Node>()
    var document: Document? = null
    /** Opaque slot for host bindings (JS wrappers, layout boxes). */
    var userData: Any? = null
    /** Where this node was last seen in its parent's children: checked before use, so a stale hint costs one indexOf (sibling lookups were a linear scan each). */
    @JvmField var indexHint = -1
    /** This node's index in [p]'s children, or -1. */
    fun indexIn(p: Node): Int {
        val h = indexHint; val ch = p.children
        if (h >= 0 && h < ch.size && ch[h] === this) return h
        val i = ch.indexOf(this); indexHint = i; return i
    }

    abstract val nodeName: String
    abstract val nodeType: Int

    open fun appendChild(c: Node): Node {
        c.parent?.removeChild(c)
        c.parent = this
        children.add(c)
        adopt(c)
        document?.mutated(this, c)
        document?.inserted(c)
        document?.ceInserted(this, c)
        return c
    }

    fun insertBefore(c: Node, ref: Node?): Node {
        if (ref == null) return appendChild(c)
        c.parent?.removeChild(c)
        val i = (if (ref.parent === this) ref.indexIn(this) else -1).let { if (it < 0) children.size else it }
        c.parent = this
        children.add(i, c)
        adopt(c)
        document?.mutated(this, c)
        document?.inserted(c)
        document?.ceInserted(this, c)
        return c
    }

    fun removeChild(c: Node): Node {
        val i = c.indexIn(this)
        if (i >= 0) { children.removeAt(i); c.parent = null; document?.mutated(this, c, i); document?.ceRemoved(this, c) }
        return c
    }

    fun replaceChild(n: Node, old: Node): Node { insertBefore(n, old); removeChild(old); return old }

    private fun adopt(c: Node) {
        val d = if (this is Document) this else document
        fun go(n: Node) { n.document = d; n.children.forEach(::go) }
        go(c)
    }

    val firstChild get() = children.firstOrNull()
    val lastChild get() = children.lastOrNull()
    val nextSibling: Node? get() { val p = parent ?: return null; val i = indexIn(p); return p.children.getOrNull(i + 1)?.also { it.indexHint = i + 1 } }
    val previousSibling: Node? get() { val p = parent ?: return null; val i = indexIn(p); return (if (i > 0) p.children[i - 1] else null)?.also { it.indexHint = i - 1 } }

    open val textContent: String
        get() = StringBuilder().also { sb -> collectText(this, sb) }.toString()

    private fun collectText(n: Node, sb: StringBuilder) {
        when (n) { is Text -> sb.append(n.data); is Element, is Document, is DocumentFragment -> n.children.forEach { collectText(it, sb) }; else -> {} }
    }

    /** In a document's tree (not detached, not only in a fragment). */
    val isConnected: Boolean get() { var x: Node = this; while (true) x = x.parent ?: return x is Document }

    fun contains(o: Node?): Boolean { var x = o; while (x != null) { if (x === this) return true; x = x.parent }; return false }

    open fun cloneNode(deep: Boolean): Node = throw UnsupportedOperationException()
    protected fun <T : Node> cloneKids(to: T, deep: Boolean): T { if (deep) children.forEach { to.appendChild(it.cloneNode(true)) }; return to }
}

class Text(var data: String) : Node() {
    override val nodeName = "#text"; override val nodeType = 3
    override val textContent get() = data
    override fun cloneNode(deep: Boolean) = Text(data)
}

class Comment(var data: String) : Node() {
    override val nodeName = "#comment"; override val nodeType = 8
    override fun cloneNode(deep: Boolean) = Comment(data)
}

class DocumentType(val name: String) : Node() {
    override val nodeName get() = name; override val nodeType = 10
    override fun cloneNode(deep: Boolean) = DocumentType(name)
}

class DocumentFragment : Node() {
    override val nodeName = "#document-fragment"; override val nodeType = 11
    override fun cloneNode(deep: Boolean) = cloneKids(DocumentFragment(), deep)
}

class Element(val localName: String, val namespace: String = HTML_NS) : Node() {
    val attrs = LinkedHashMap<String, String>()
    override val nodeType = 1
    override val nodeName get() = if (namespace == HTML_NS) localName.uppercase() else localName
    val tagName get() = nodeName

    var id: String get() = attrs["id"] ?: ""; set(v) { setAttribute("id", v) }
    val className: String get() = attrs["class"] ?: ""
    /**
     * The class tokens, split once per class attribute value: selector matching asks for them for every rule it tries, so they are
     * kept without a map lookup, and dropped by [setAttribute], [removeAttribute] and [attrsReplaced] (call it after writing [attrs] directly).
     */
    val classList: List<String> get() = classCache ?: (attrs["class"]?.let { splitClasses(it) } ?: emptyList()).also { classCache = it }
    @Volatile private var classCache: List<String>? = null
    fun attrsReplaced() { classCache = null }

    fun getAttribute(n: String): String? = attrs[n.lowercase()]
    fun hasAttribute(n: String) = attrs.containsKey(n.lowercase())
    fun setAttribute(n: String, v: String) { val k = if (namespace == HTML_NS) n.lowercase() else n; val old = attrs.put(k, v); if (k == "class") classCache = null; document?.attributeChanged(this, n, old); if (customDef != null) document?.ceAttribute(this, k, old, v) }
    fun removeAttribute(n: String) { val k = n.lowercase(); val old = attrs.remove(k); if (k == "class") classCache = null; document?.attributeChanged(this, n, old); if (customDef != null && old != null) document?.ceAttribute(this, k, old, null) }

    /** Custom element state (see the JS layer's CustomElements): 0 = undefined (not upgraded, or not a custom name), 1 = custom, 2 = failed. */
    @JvmField var customState = 0
    /** The custom element definition this element was upgraded or built with (opaque here); set while an upgrade runs and once it is custom. */
    @JvmField var customDef: Any? = null

    val childElements: List<Element> get() = children.filterIsInstance<Element>()

    // fixed-arity forms first: a vararg call allocates its array, and layout asks this several times per element
    fun isHtml(a: String) = namespace == HTML_NS && localName == a
    fun isHtml(a: String, b: String) = namespace == HTML_NS && (localName == a || localName == b)
    fun isHtml(a: String, b: String, c: String) = namespace == HTML_NS && (localName == a || localName == b || localName == c)
    fun isHtml(a: String, b: String, c: String, d: String) = namespace == HTML_NS && (localName == a || localName == b || localName == c || localName == d)
    fun isHtml(a: String, b: String, c: String, d: String, e: String) = namespace == HTML_NS && (localName == a || localName == b || localName == c || localName == d || localName == e)
    fun isHtml(vararg names: String) = namespace == HTML_NS && localName in names

    override fun cloneNode(deep: Boolean): Node {
        val e = Element(localName, namespace); e.attrs.putAll(attrs); e.scriptStarted = scriptStarted
        if (deep) templateContent?.let { c -> val nc = e.templateContent!!; c.children.forEach { nc.appendChild(it.cloneNode(true)) } }
        return cloneKids(e, deep)
    }

    private var content: DocumentFragment? = null
    /**
     * A `<template>`'s contents: the parser puts what is inside the tag here, not under the element, so the page never lays it out, queries it
     * or runs its scripts. `null` for every other element. There is no separate inert document: the nodes' [document] is the page's.
     */
    val templateContent: DocumentFragment? get() = if (namespace == HTML_NS && localName == "template") content ?: DocumentFragment().also { it.document = document; content = it } else null

    /** `<script>` processing state (HTML's "already started", "parser-inserted" and "force async" flags). */
    var scriptStarted = false
    var parserInserted = false
    var forceAsync = true

    /** Descendant elements in tree order (an explicit stack: no coroutine per level). */
    fun descendants(): Sequence<Element> = Sequence { DescendantIterator(this) }

    /** Pending form/input state owned by the engine. */
    var formValue: String? = null
        set(v) { if (field != v) { val was = field.isNullOrEmpty(); field = v; document?.formStateChanged(this, was != v.isNullOrEmpty()) } }   // typing only matters to the layout when the field becomes empty or not (:placeholder-shown)
    var checked: Boolean? = null
        set(v) { if (field != v) { field = v; document?.formStateChanged(this) } }
    var selectedIndex: Int? = null
    var scrollTop = 0.0
    var scrollLeft = 0.0

    override fun toString() = "<$localName>"
    companion object { const val HTML_NS = "http://www.w3.org/1999/xhtml"; const val SVG_NS = "http://www.w3.org/2000/svg" }
}

/** Class names and attribute names used in a page's selectors, and whether any declaration uses `attr()`. */
class StyleFeatures(val classes: Set<String>, val attributes: Set<String>, val attrFunction: Boolean, val usesEmpty: Boolean = true)

internal fun splitClasses(s: String): List<String> {
    var out: ArrayList<String>? = null; var i = 0; val n = s.length
    while (i < n) {
        while (i < n && s[i].isClassSpace()) i++
        val st = i
        while (i < n && !s[i].isClassSpace()) i++
        if (i > st) (out ?: ArrayList<String>(4).also { out = it }).add(s.substring(st, i))
    }
    return out ?: emptyList()
}
private fun Char.isClassSpace() = this == ' ' || this == '\t' || this == '\n' || this == '\r' || this == '\u000c'

private class DescendantIterator(root: Element) : Iterator<Element> {
    // (parent, next child index) pairs; children are read live and the next element is found only when asked for, as the old lazy sequence did
    private val parents = ArrayList<Node>(); private val idx = ArrayList<Int>()
    private var next: Element? = null
    private var ready = false
    init { parents.add(root); idx.add(0) }
    private fun advance() {
        ready = true; next = null
        while (parents.isNotEmpty()) {
            val top = parents.size - 1
            val p = parents[top]; val i = idx[top]
            if (i >= p.children.size) { parents.removeAt(top); idx.removeAt(top); continue }
            idx[top] = i + 1
            val c = p.children[i]
            if (c is Element) { next = c; parents.add(c); idx.add(0); return }
        }
    }
    override fun hasNext(): Boolean { if (!ready) advance(); return next != null }
    override fun next(): Element { if (!ready) advance(); val n = next ?: throw NoSuchElementException(); ready = false; return n }
}

interface InsertionHook {
    fun inserted(nodes: List<Node>)
    fun attributeSet(e: Element, name: String)
}

class Document : Node() {
    override val nodeName = "#document"; override val nodeType = 9
    var url: String = "about:blank"
    var quirks = false
    var title: String? = null
    var mutationListener: ((Node) -> Unit)? = null
    /** Called after a child was removed: the old parent, the child and the index it had (NodeIterators adjust their position). */
    var removalListener: ((Node, Node, Int) -> Unit)? = null
    var attributeListener: ((Element, String) -> Unit)? = null
    /** Bumped by every change. */
    var version = 0
    /** Bumped only by changes that can change how the page looks (see [affectsRendering]): layouts are cached against this one. */
    var renderVersion = 0
    /** Bumped only by changes that can change computed styles (not text, unless a sheet uses `:empty`): styles are reused against this one. */
    @Volatile var styleVersion = 0; private set
    /** A control's checked state or value changed (`:checked`, `:placeholder-shown`). */
    fun formStateChanged(e: Element, looks: Boolean = true) { if (looks) renderVersion++; styleChange { it.attrs.add(e); it.attrNames.add(""); it.attrOld.add(null) } }   // a layout cached against renderVersion must see it (a checkbox that opens Wikipedia's menu mask)

    /**
     * The style-relevant changes since a style pass last took them with [takeStyleChanges]: elements whose attributes (or form state)
     * changed, nodes inserted, and parents that lost or gained children (or whose text changed). A restyle redoes only what these can
     * reach. Recorded with [styleVersion] under one lock, since scripts change the DOM on their own thread while a layout styles it.
     */
    class StyleChanges {
        val attrs = ArrayList<Element>(); val inserted = ArrayList<Node>()
        /** For each of [attrs]: the attribute's name (lower case; "" for a form control's state) and its value before. */
        val attrNames = ArrayList<String>(); val attrOld = ArrayList<String?>()
        /** Parents that lost an element child, with where it was (an index into their children now). */
        val removed = ArrayList<Node>(); val removedAt = ArrayList<Int>()
        /** Parents whose text children changed (only `:empty` sees that). */
        val textChanged = ArrayList<Node>()
        var all = false
        /** Why [all] was set, for the diagnostics. */
        var why = ""
        val size get() = attrs.size + inserted.size + removed.size + textChanged.size
        fun clear() { attrs.clear(); attrNames.clear(); attrOld.clear(); inserted.clear(); removed.clear(); removedAt.clear(); textChanged.clear() }
    }
    /** One list per taker (the page's layouts and its scripts' keep separate style passes), so one never takes the other's changes. */
    private val styleChanges = java.util.IdentityHashMap<Any, StyleChanges>(2)
    private val styleLock = Any()
    private inline fun styleChange(f: (StyleChanges) -> Unit) = synchronized(styleLock) {
        styleVersion++
        for (c in styleChanges.values) if (!c.all) { f(c); if (c.size > MAX_STYLE_CHANGES) { c.all = true; c.why = "over $MAX_STYLE_CHANGES changes"; c.clear() } }
    }
    /** The [styleVersion] and the changes [taker] hasn't taken yet (all of them, the first time); later changes start a new list. */
    fun takeStyleChanges(taker: Any): Pair<Int, StyleChanges> = synchronized(styleLock) {
        val c = styleChanges[taker] ?: StyleChanges().also { it.all = true }
        styleChanges[taker] = StyleChanges(); styleVersion to c
    }
    /**
     * What the page's stylesheets look at, set by the layout that scripts force (null until then: every change counts). Only grows,
     * so a stale value never hides a change: a stylesheet added later is itself a change that counts.
     */
    @Volatile var styleFeatures: StyleFeatures? = null

    init { document = this }
    private companion object { const val MAX_STYLE_CHANGES = 20000 }

    /** [n]'s content changed: its text, or its children ([child] inserted or removed). */
    fun mutated(n: Node, child: Node? = null, removedAt: Int = -1) {
        version++
        if (removedAt >= 0 && child != null) removalListener?.invoke(n, child, removedAt)
        if (affectsRendering(n, child)) {
            renderVersion++
            // text (its own change, or a text node added or removed) only matters to style through :empty
            if (!(n is Text || child is Text) || styleFeatures?.usesEmpty != false) styleChange { c ->
                when {
                    n is Text -> n.parent?.let { c.textChanged.add(it) }
                    child is Text -> c.textChanged.add(n)
                    child != null && child.parent === n -> c.inserted.add(child)
                    child != null && removedAt >= 0 -> { c.removed.add(n); c.removedAt.add(removedAt) }
                    else -> { c.all = true; c.why = "${n.javaClass.simpleName} changed without a child" }
                }
            }
            mutationListener?.invoke(n)
        }
    }
    fun attributeChanged(e: Element, name: String, old: String? = null) {
        version++
        if (attributeAffectsRendering(e, name.lowercase(), old)) { renderVersion++; styleChange { it.attrs.add(e); it.attrNames.add(name.lowercase()); it.attrOld.add(old) }; attributeListener?.invoke(e, name) }
        insertionHook?.attributeSet(e, name.lowercase())
    }

    /** Nothing in a detached subtree, a comment, or a script (or text) in `<head>` is rendered. */
    private fun affectsRendering(n: Node, child: Node?): Boolean {
        if (n is Comment || child is Comment) return false
        if (!n.isConnected) return false
        if (n is Text) return (n.parent as? Element)?.isHtml("script") != true
        if (n is Element && n.isHtml("head") && (child is Text || child is Element && child.isHtml("script"))) return false
        if (n is Element && n.isHtml("script")) return false
        return true
    }
    /** `data-*`/`aria-*` attributes and class tokens no selector (or `attr()`) mentions don't change style; neither does anything detached. */
    private fun attributeAffectsRendering(e: Element, name: String, old: String?): Boolean {
        if (!e.isConnected) return false
        val f = styleFeatures ?: return true
        if (name == "class" && e.namespace == Element.HTML_NS) {
            val now = e.classList; val before = old?.let { splitClasses(it) } ?: emptyList()
            return now.any { it !in before && it in f.classes } || before.any { it !in now && it in f.classes }
        }
        if (name.startsWith("data-") || name.startsWith("aria-")) return f.attrFunction || name in f.attributes
        return true
    }

    /** Custom element reactions: told about connected insertions and removals and about attribute changes of custom elements; installed by the first `customElements.define`. */
    interface CustomElementHook {
        fun inserted(root: Node)
        fun removed(root: Node)
        fun attribute(e: Element, name: String, old: String?, value: String?)
        fun flush()
    }
    @JvmField var customElements: CustomElementHook? = null
    /** Nesting of [batch] calls as the custom element reactions see it (a reaction's own DOM calls start from 0). */
    @JvmField var ceDepth = 0
    internal fun ceInserted(parent: Node, c: Node) { val h = customElements ?: return; if (!parent.isConnected) return; h.inserted(c); if (ceDepth == 0) h.flush() }
    internal fun ceRemoved(parent: Node, c: Node) { val h = customElements ?: return; if (!parent.isConnected) return; h.removed(c); if (ceDepth == 0) h.flush() }
    internal fun ceAttribute(e: Element, name: String, old: String?, value: String?) { val h = customElements ?: return; h.attribute(e, name, old, value); if (ceDepth == 0) h.flush() }

    /** Told about nodes inserted anywhere under this document (connected or not) and attribute changes: the script runner prepares `<script>`s here. */
    var insertionHook: InsertionHook? = null
    private var batchDepth = 0
    private val insertedNodes = ArrayList<Node>()
    fun inserted(n: Node) { if (insertionHook == null) return; insertedNodes.add(n); if (batchDepth == 0) flushInserted() }
    /** Run [f] (one DOM operation that inserts several nodes) and report its insertions together afterwards, as the DOM's post-insertion steps do. */
    fun <T> batch(f: () -> T): T { batchDepth++; ceDepth++; try { return f() } finally { if (--batchDepth == 0) flushInserted(); if (--ceDepth == 0) customElements?.flush() } }
    private fun flushInserted() {
        if (insertedNodes.isEmpty()) return
        val l = ArrayList(insertedNodes); insertedNodes.clear()
        insertionHook?.inserted(l)
    }

    val documentElement: Element? get() = children.firstOrNull { it is Element } as Element?
    val head: Element? get() = documentElement?.childElements?.firstOrNull { it.localName == "head" }
    val body: Element? get() = documentElement?.childElements?.firstOrNull { it.localName == "body" || it.localName == "frameset" }

    fun createElement(name: String) = Element(name.lowercase()).also { it.document = this }
    fun createTextNode(s: String) = Text(s).also { it.document = this }

    fun getElementById(id: String): Element? = documentElement?.let { r -> if (r.id == id) r else r.descendants().firstOrNull { it.id == id } }
    fun getElementsByTagName(n: String): List<Element> {
        val l = n.lowercase(); val r = documentElement ?: return emptyList()
        return (sequenceOf(r) + r.descendants()).filter { l == "*" || it.localName == l }.toList()
    }
    override fun cloneNode(deep: Boolean): Node = cloneKids(Document(), deep)
}

/** The HTML Standard's "valid custom element name" (PotentialCustomElementName, minus the reserved names). */
object CustomNames {
    private val RESERVED = setOf("annotation-xml", "color-profile", "font-face", "font-face-src", "font-face-uri", "font-face-format", "font-face-name", "missing-glyph")
    private fun pcenChar(c: Int) = c == '-'.code || c == '.'.code || c in '0'.code..'9'.code || c == '_'.code || c in 'a'.code..'z'.code || c == 0xB7 || c in 0xC0..0xD6 || c in 0xD8..0xF6 ||
        c in 0xF8..0x37D || c in 0x37F..0x1FFF || c in 0x200C..0x200D || c in 0x203F..0x2040 || c in 0x2070..0x218F || c in 0x2C00..0x2FEF || c in 0x3001..0xD7FF ||
        c in 0xF900..0xFDCF || c in 0xFDF0..0xFFFD || c in 0x10000..0xEFFFF
    fun isValid(name: String): Boolean {
        if (name.isEmpty() || name[0] !in 'a'..'z' || '-' !in name || name in RESERVED) return false
        var i = 0
        while (i < name.length) { val cp = name.codePointAt(i); if (!pcenChar(cp)) return false; i += Character.charCount(cp) }
        return true
    }
}
