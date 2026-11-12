package app.palladium.engine.dom

abstract class Node {
    var parent: Node? = null
    val children = ArrayList<Node>()
    var document: Document? = null
    /** Opaque slot for host bindings (JS wrappers, layout boxes). */
    var userData: Any? = null

    abstract val nodeName: String
    abstract val nodeType: Int

    open fun appendChild(c: Node): Node {
        c.parent?.removeChild(c)
        c.parent = this
        children.add(c)
        adopt(c)
        document?.mutated(this, c)
        document?.inserted(c)
        return c
    }

    fun insertBefore(c: Node, ref: Node?): Node {
        if (ref == null) return appendChild(c)
        c.parent?.removeChild(c)
        val i = children.indexOf(ref).let { if (it < 0) children.size else it }
        c.parent = this
        children.add(i, c)
        adopt(c)
        document?.mutated(this, c)
        document?.inserted(c)
        return c
    }

    fun removeChild(c: Node): Node {
        if (children.remove(c)) { c.parent = null; document?.mutated(this, c) }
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
    val nextSibling: Node? get() { val p = parent ?: return null; val i = p.children.indexOf(this); return p.children.getOrNull(i + 1) }
    val previousSibling: Node? get() { val p = parent ?: return null; val i = p.children.indexOf(this); return p.children.getOrNull(i - 1) }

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
    /** The class tokens; split once per class attribute value (selector matching asks for them for every rule it tries). */
    val classList: List<String> get() {
        val src = attrs["class"] ?: return emptyList()
        val c = classCache
        if (c != null && c.first === src) return c.second
        return splitClasses(src).also { classCache = src to it }
    }
    @Volatile private var classCache: Pair<String, List<String>>? = null

    fun getAttribute(n: String): String? = attrs[n.lowercase()]
    fun hasAttribute(n: String) = attrs.containsKey(n.lowercase())
    fun setAttribute(n: String, v: String) { val old = attrs.put(if (namespace == HTML_NS) n.lowercase() else n, v); document?.attributeChanged(this, n, old) }
    fun removeAttribute(n: String) { val old = attrs.remove(n.lowercase()); document?.attributeChanged(this, n, old) }

    val childElements: List<Element> get() = children.filterIsInstance<Element>()

    fun isHtml(vararg names: String) = namespace == HTML_NS && localName in names

    override fun cloneNode(deep: Boolean): Node {
        val e = Element(localName, namespace); e.attrs.putAll(attrs); e.scriptStarted = scriptStarted; return cloneKids(e, deep)
    }

    /** `<script>` processing state (HTML's "already started", "parser-inserted" and "force async" flags). */
    var scriptStarted = false
    var parserInserted = false
    var forceAsync = true

    /** Descendant elements in tree order (an explicit stack: no coroutine per level). */
    fun descendants(): Sequence<Element> = Sequence { DescendantIterator(this) }

    /** Pending form/input state owned by the engine. */
    var formValue: String? = null
        set(v) { if (field != v) { field = v; document?.formStateChanged() } }
    var checked: Boolean? = null
        set(v) { if (field != v) { field = v; document?.formStateChanged() } }
    var selectedIndex: Int? = null
    var scrollTop = 0.0
    var scrollLeft = 0.0

    override fun toString() = "<$localName>"
    companion object { const val HTML_NS = "http://www.w3.org/1999/xhtml"; const val SVG_NS = "http://www.w3.org/2000/svg" }
}

/** Class names and attribute names used in a page's selectors, and whether any declaration uses `attr()`. */
class StyleFeatures(val classes: Set<String>, val attributes: Set<String>, val attrFunction: Boolean, val usesEmpty: Boolean = true)

private fun splitClasses(s: String): List<String> {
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
    var attributeListener: ((Element, String) -> Unit)? = null
    /** Bumped by every change. */
    var version = 0
    /** Bumped only by changes that can change how the page looks (see [affectsRendering]): layouts are cached against this one. */
    var renderVersion = 0
    /** Bumped only by changes that can change computed styles (not text, unless a sheet uses `:empty`): styles are reused against this one. */
    var styleVersion = 0
    /** A control's checked state or value changed (`:checked`, `:placeholder-shown`). */
    fun formStateChanged() { styleVersion++ }
    /**
     * What the page's stylesheets look at, set by the layout that scripts force (null until then: every change counts). Only grows,
     * so a stale value never hides a change: a stylesheet added later is itself a change that counts.
     */
    @Volatile var styleFeatures: StyleFeatures? = null

    init { document = this }

    /** [n]'s content changed: its text, or its children ([child] inserted or removed). */
    fun mutated(n: Node, child: Node? = null) {
        version++
        if (affectsRendering(n, child)) {
            renderVersion++
            // text (its own change, or a text node added or removed) only matters to style through :empty
            if (!(n is Text || child is Text) || styleFeatures?.usesEmpty != false) styleVersion++
            mutationListener?.invoke(n)
        }
    }
    fun attributeChanged(e: Element, name: String, old: String? = null) {
        version++
        if (attributeAffectsRendering(e, name.lowercase(), old)) { renderVersion++; styleVersion++; attributeListener?.invoke(e, name) }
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

    /** Told about nodes inserted anywhere under this document (connected or not) and attribute changes: the script runner prepares `<script>`s here. */
    var insertionHook: InsertionHook? = null
    private var batchDepth = 0
    private val insertedNodes = ArrayList<Node>()
    fun inserted(n: Node) { if (insertionHook == null) return; insertedNodes.add(n); if (batchDepth == 0) flushInserted() }
    /** Run [f] (one DOM operation that inserts several nodes) and report its insertions together afterwards, as the DOM's post-insertion steps do. */
    fun <T> batch(f: () -> T): T { batchDepth++; try { return f() } finally { if (--batchDepth == 0) flushInserted() } }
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
