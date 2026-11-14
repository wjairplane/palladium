package app.palladium.engine.js.dom

import app.palladium.engine.dom.Document
import app.palladium.engine.dom.Node
import app.palladium.engine.js.*
import java.lang.ref.WeakReference

/** What `TreeWalker` and `NodeIterator` share: the root, `whatToShow`, the filter and the re-entrancy guard (DOM Standard, "traversal"). */
private abstract class TraversalObj(proto: JSObject?, val root: Node, val whatToShow: Long, val filter: JSObject?) : JSObject(proto) {
    var active = false
}

private class TreeWalkerObj(proto: JSObject?, root: Node, what: Long, filter: JSObject?) : TraversalObj(proto, root, what, filter) {
    var current: Node = root
    override val className get() = "TreeWalker"
}

private class NodeIteratorObj(proto: JSObject?, root: Node, what: Long, filter: JSObject?) : TraversalObj(proto, root, what, filter) {
    var reference: Node = root
    var pointerBefore = true
    override val className get() = "NodeIterator"
}

/**
 * `NodeFilter`, `TreeWalker`, `NodeIterator`, `document.createTreeWalker` and `document.createNodeIterator`, following the DOM Standard's
 * algorithms step by step. A NodeIterator keeps itself valid across removals (the "pre-removing steps": see [Document.removalListener]);
 * iterators are held weakly by their document.
 */
object Traversal {
    private const val ACCEPT = 1; private const val REJECT = 2; private const val SKIP = 3

    fun install(r: Realm, docProto: JSObject, wrap: (Node?) -> Any?, nodeOf: (Any?) -> Node?) = with(r) {
        val illegal: NativeImpl = { _, _, _ -> throw typeError("Illegal constructor") }
        val nf = nativeCtor("NodeFilter", 0, illegal)
        for ((k, v) in listOf("FILTER_ACCEPT" to 1L, "FILTER_REJECT" to 2L, "FILTER_SKIP" to 3L, "SHOW_ALL" to 0xFFFFFFFFL, "SHOW_ELEMENT" to 1L, "SHOW_ATTRIBUTE" to 2L, "SHOW_TEXT" to 4L,
                "SHOW_CDATA_SECTION" to 8L, "SHOW_ENTITY_REFERENCE" to 16L, "SHOW_ENTITY" to 32L, "SHOW_PROCESSING_INSTRUCTION" to 64L, "SHOW_COMMENT" to 128L, "SHOW_DOCUMENT" to 256L,
                "SHOW_DOCUMENT_TYPE" to 512L, "SHOW_DOCUMENT_FRAGMENT" to 1024L, "SHOW_NOTATION" to 2048L)) nf.defineData(k, v.toDouble(), 0)
        global.defineData("NodeFilter", nf, PWC)

        val twProto = JSObject(objectProto); val niProto = JSObject(objectProto)
        for ((n, p) in listOf("TreeWalker" to twProto, "NodeIterator" to niProto)) {
            val c = nativeCtor(n, 0, illegal); c.defineData("prototype", p, 0); p.defineData("constructor", c, PWC); p.defineData(symToStringTag, n, PC); global.defineData(n, c, PWC)
        }

        fun invalidState(): Nothing {
            val ctor = global.get("DOMException", global)
            throw JSException(if (ctor is JSObject) construct(ctor, arrayOf("The iterator is already active.", "InvalidStateError")) else typeError("The iterator is already active."))
        }
        fun accept(t: TraversalObj, n: Node): Int {
            if (t.active) invalidState()
            if (t.whatToShow and (1L shl (n.nodeType - 1)) == 0L) return SKIP
            val f = t.filter ?: return ACCEPT
            t.active = true
            try {
                val res = if (JS.isCallable(f)) call(f, Undefined, arrayOf(wrap(n)))
                else { val m = f.get("acceptNode", f); if (!JS.isCallable(m)) throw typeError("Failed to execute filter: object does not have an acceptNode method."); call(m, f, arrayOf(wrap(n))) }
                return (JS.toUint32(res) and 0xFFFF).toInt()
            } finally { t.active = false }
        }

        fun lastInclusiveDescendant(n: Node): Node { var x = n; while (x.children.isNotEmpty()) x = x.children.last(); return x }
        /** The node after [n] in tree order inside [root] (null at the end). */
        fun following(n: Node, root: Node): Node? {
            n.children.firstOrNull()?.let { return it }
            var x: Node? = n
            while (x != null && x !== root) { x.nextSibling?.let { return it }; x = x.parent }
            return null
        }
        fun preceding(n: Node, root: Node): Node? {
            if (n === root) return null
            val prev = n.previousSibling
            return if (prev != null) lastInclusiveDescendant(prev) else n.parent
        }

        // ---- TreeWalker
        fun tw(t: Any?) = t as? TreeWalkerObj ?: throw typeError("Illegal invocation")
        getter(twProto, "root") { t, _, _ -> wrap(tw(t).root) }
        getter(twProto, "whatToShow") { t, _, _ -> tw(t).whatToShow.toDouble() }
        getter(twProto, "filter") { t, _, _ -> tw(t).filter ?: JSNull }
        accessor(twProto, "currentNode", { t, _, _ -> wrap(tw(t).current) }) { t, a, _ -> tw(t).current = nodeOf(a.arg(0)) ?: throw typeError("Failed to set the 'currentNode' property on 'TreeWalker': The provided value is not of type 'Node'."); Undefined }
        method(twProto, "parentNode", 0) { t, _, _ ->
            val w = tw(t); var n: Node? = w.current
            while (n != null && n !== w.root) { n = n.parent; if (n != null && accept(w, n) == ACCEPT) { w.current = n; return@method wrap(n) } }
            JSNull
        }
        fun traverseChildren(w: TreeWalkerObj, first: Boolean): Node? {
            var node: Node? = if (first) w.current.children.firstOrNull() else w.current.children.lastOrNull()
            while (node != null) {
                val res = accept(w, node)
                if (res == ACCEPT) { w.current = node; return node }
                if (res == SKIP) {
                    val child = if (first) node.children.firstOrNull() else node.children.lastOrNull()
                    if (child != null) { node = child; continue }
                }
                while (node != null) {
                    val sibling = if (first) node.nextSibling else node.previousSibling
                    if (sibling != null) { node = sibling; break }
                    val parent = node.parent
                    if (parent == null || parent === w.root || parent === w.current) return null
                    node = parent
                }
            }
            return null
        }
        method(twProto, "firstChild", 0) { t, _, _ -> wrap(traverseChildren(tw(t), true)) }
        method(twProto, "lastChild", 0) { t, _, _ -> wrap(traverseChildren(tw(t), false)) }
        fun traverseSiblings(w: TreeWalkerObj, next: Boolean): Node? {
            var node: Node = w.current
            if (node === w.root) return null
            while (true) {
                var sibling = if (next) node.nextSibling else node.previousSibling
                while (sibling != null) {
                    node = sibling
                    val res = accept(w, node)
                    if (res == ACCEPT) { w.current = node; return node }
                    sibling = if (next) node.children.firstOrNull() else node.children.lastOrNull()
                    if (res == REJECT || sibling == null) sibling = if (next) node.nextSibling else node.previousSibling
                }
                node = node.parent ?: return null
                if (node === w.root) return null
                if (accept(w, node) == ACCEPT) return null
            }
        }
        method(twProto, "nextSibling", 0) { t, _, _ -> wrap(traverseSiblings(tw(t), true)) }
        method(twProto, "previousSibling", 0) { t, _, _ -> wrap(traverseSiblings(tw(t), false)) }
        method(twProto, "previousNode", 0) { t, _, _ ->
            val w = tw(t); var node: Node = w.current
            while (node !== w.root) {
                var sibling = node.previousSibling
                while (sibling != null) {
                    node = sibling
                    var res = accept(w, node)
                    while (res != REJECT && node.children.isNotEmpty()) { node = node.children.last(); res = accept(w, node) }
                    if (res == ACCEPT) { w.current = node; return@method wrap(node) }
                    sibling = node.previousSibling
                }
                if (node === w.root) return@method JSNull
                node = node.parent ?: return@method JSNull
                if (accept(w, node) == ACCEPT) { w.current = node; return@method wrap(node) }
            }
            JSNull
        }
        method(twProto, "nextNode", 0) { t, _, _ ->
            val w = tw(t); var node: Node = w.current; var res = ACCEPT
            while (true) {
                while (res != REJECT && node.children.isNotEmpty()) {
                    node = node.children.first(); res = accept(w, node)
                    if (res == ACCEPT) { w.current = node; return@method wrap(node) }
                }
                var temporary: Node? = node; var found = false
                while (temporary != null) {
                    if (temporary === w.root) return@method JSNull
                    val sibling = temporary.nextSibling
                    if (sibling != null) { node = sibling; found = true; break }
                    temporary = temporary.parent
                }
                if (!found) return@method JSNull   // current node outside the root's tree: nothing follows
                res = accept(w, node)
                if (res == ACCEPT) { w.current = node; return@method wrap(node) }
            }
            @Suppress("UNREACHABLE_CODE") JSNull
        }

        // ---- NodeIterator
        fun ni(t: Any?) = t as? NodeIteratorObj ?: throw typeError("Illegal invocation")
        getter(niProto, "root") { t, _, _ -> wrap(ni(t).root) }
        getter(niProto, "referenceNode") { t, _, _ -> wrap(ni(t).reference) }
        getter(niProto, "pointerBeforeReferenceNode") { t, _, _ -> ni(t).pointerBefore }
        getter(niProto, "whatToShow") { t, _, _ -> ni(t).whatToShow.toDouble() }
        getter(niProto, "filter") { t, _, _ -> ni(t).filter ?: JSNull }
        method(niProto, "detach", 0) { _, _, _ -> Undefined }
        fun traverse(it: NodeIteratorObj, next: Boolean): Node? {
            var node: Node = it.reference; var before = it.pointerBefore
            while (true) {
                if (next) { if (!before) node = following(node, it.root) ?: return null else before = false }
                else { if (before) node = preceding(node, it.root) ?: return null else before = true }
                if (accept(it, node) == ACCEPT) break
            }
            it.reference = node; it.pointerBefore = before
            return node
        }
        method(niProto, "nextNode", 0) { t, _, _ -> wrap(traverse(ni(t), true)) }
        method(niProto, "previousNode", 0) { t, _, _ -> wrap(traverse(ni(t), false)) }

        // the pre-removing steps, run after the removal from the old parent [p] at index [i] (the tree outside the removed subtree is intact)
        val iterators = java.util.WeakHashMap<Document, ArrayList<WeakReference<NodeIteratorObj>>>()
        fun removed(p: Node, x: Node, i: Int, it: NodeIteratorObj) {
            if (x === it.root || !x.contains(it.reference)) return
            if (it.pointerBefore) {
                var parent: Node? = p; var idx = i; var next: Node? = null
                while (parent != null) {
                    next = parent.children.getOrNull(idx)
                    if (next != null || parent === it.root) break
                    idx = (parent.parent?.let { pp -> parent!!.indexIn(pp) } ?: break) + 1
                    parent = parent.parent
                }
                if (next != null) { it.reference = next; return }
                it.pointerBefore = false
            }
            it.reference = p.children.getOrNull(i - 1)?.let { lastInclusiveDescendant(it) } ?: p
        }
        fun track(d: Document, it: NodeIteratorObj) {
            val list = iterators.getOrPut(d) { ArrayList() }
            list.removeAll { w -> w.get() == null }
            list.add(WeakReference(it))
            d.removalListener = { p, x, i -> iterators[d]?.forEach { w -> w.get()?.let { o -> removed(p, x, i, o) } } }
        }

        fun args(a: Array<Any?>, what: String): Triple<Node, Long, JSObject?> {
            if (a.isEmpty()) throw typeError("Failed to execute '$what' on 'Document': 1 argument required, but only 0 present.")
            val root = nodeOf(a[0]) ?: throw typeError("Failed to execute '$what' on 'Document': parameter 1 is not of type 'Node'.")
            val show = if (a.arg(1) === Undefined) 0xFFFFFFFFL else JS.toUint32(a[1])
            val f = a.arg(2)
            if (f !== Undefined && f !== JSNull && f !is JSObject) throw typeError("Failed to execute '$what' on 'Document': parameter 3 is not of type 'NodeFilter'.")
            return Triple(root, show, f as? JSObject)
        }
        method(docProto, "createTreeWalker", 1) { _, a, _ -> val (root, show, f) = args(a, "createTreeWalker"); TreeWalkerObj(twProto, root, show, f) }
        method(docProto, "createNodeIterator", 1) { t, a, _ ->
            val (root, show, f) = args(a, "createNodeIterator")
            NodeIteratorObj(niProto, root, show, f).also { o -> (root.document ?: (root as? Document) ?: (nodeOf(t) as? Document))?.let { track(it, o) } }
        }
    }
}
