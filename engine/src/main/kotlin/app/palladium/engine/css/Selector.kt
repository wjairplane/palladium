package app.palladium.engine.css

import app.palladium.engine.dom.Element
import app.palladium.engine.dom.ShadowRoot

/** SLOT: the compound on the left matches the slot the subject is assigned to (`::slotted()`); PART: the host of the shadow tree the subject is in (`::part()`). */
enum class Comb { NONE, DESCENDANT, CHILD, NEXT, SUBSEQUENT, SLOT, PART }

sealed class Simple {
    data class Type(val name: String) : Simple() { val lower = name.lowercase() }
    object Universal : Simple()
    data class Id(val id: String) : Simple()
    data class Class(val cls: String) : Simple()
    data class Attr(val name: String, val op: String?, val value: String, val ci: Boolean) : Simple()
    data class Pseudo(val name: String, val arg: String?, val inner: List<Selector>? = null, val a: Int = 0, val b: Int = 0) : Simple()
    data class PseudoElement(val name: String) : Simple()
}

class Compound(val parts: List<Simple>, val comb: Comb) // comb = combinator linking to the *previous* (left) compound

class Selector(val compounds: List<Compound>) {
    val pseudoElement: String? = compounds.last().parts.filterIsInstance<Simple.PseudoElement>().firstOrNull()?.name
    val specificity: Int = run {
        var a = 0; var b = 0; var c = 0
        fun add(parts: List<Simple>) {
            for (p in parts) when (p) {
                is Simple.Id -> a++
                is Simple.Class, is Simple.Attr -> b++
                is Simple.Type -> c++
                is Simple.Pseudo -> when (p.name) {
                    "where" -> {}
                    "-slotted" -> { c++; p.inner?.maxByOrNull { it.specificity }?.let { sel -> val sp = sel.specificity; a += sp shr 20; b += (sp shr 10) and 0x3ff; c += sp and 0x3ff } }
                    "-part" -> c++
                    "host", "host-context" -> { b++; p.inner?.maxByOrNull { it.specificity }?.let { sel -> val sp = sel.specificity; a += sp shr 20; b += (sp shr 10) and 0x3ff; c += sp and 0x3ff } }
                    "is", "not", "has" -> p.inner?.maxByOrNull { it.specificity }?.let { sel -> val sp = sel.specificity; a += sp shr 20; b += (sp shr 10) and 0x3ff; c += sp and 0x3ff }
                    else -> b++
                }
                is Simple.PseudoElement -> c++
                else -> {}
            }
        }
        compounds.forEach { add(it.parts) }
        (a shl 20) or (b shl 10) or c
    }

    /**
     * Keys ([AncestorFilter.key]) of the ids, classes and type names in the compounds that must match ancestors of the subject (those
     * reached from it through descendant and child combinators only): one missing from the [AncestorFilter] of a style pass rejects
     * the selector without walking up the tree.
     */
    private val ancestorKeys: IntArray = run {
        val out = ArrayList<Int>()
        for (i in compounds.size - 2 downTo 0) {
            val comb = compounds[i + 1].comb
            if (comb != Comb.DESCENDANT && comb != Comb.CHILD) break
            for (p in compounds[i].parts) when (p) {
                is Simple.Id -> out.add(AncestorFilter.key(p.id, 1)); is Simple.Class -> out.add(AncestorFilter.key(p.cls, 2)); is Simple.Type -> out.add(AncestorFilter.key(p.lower, 3))
                else -> {}
            }
        }
        out.toIntArray()
    }

    /** For each compound: whether it names `:host` (its element may be the host of the shadow tree the compound on its right is in). */
    private val hostAt: BooleanArray = BooleanArray(compounds.size) { k -> compounds[k].parts.any { it is Simple.Pseudo && (it.name == "host" || it.name == "host-context") } }
    /** The selector says `:host`, `::slotted()` or `::part()`: it needs a shadow tree around it ([StyleEngine] files it apart). */
    val isHostRule: Boolean get() = hostAt.any { it }
    val isSlottedRule: Boolean = compounds.last().parts.any { it is Simple.Pseudo && it.name == "-slotted" }
    val isPartRule: Boolean = compounds.last().parts.any { it is Simple.Pseudo && it.name == "-part" }

    fun matches(e: Element, ctx: MatchContext = MatchContext.NONE): Boolean {
        val f = ctx.ancestors
        if (f != null && f.top === e) for (k in ancestorKeys.indices) if (!f.mayContain(ancestorKeys[k])) return false
        return matchFrom(compounds.size - 1, e, ctx)
    }

    private fun matchFrom(i: Int, e: Element, ctx: MatchContext): Boolean {
        val c = compounds[i]
        if (!matchCompound(c.parts, e, ctx)) return false
        if (i == 0) return true
        return when (c.comb) {
            Comb.CHILD -> up(e, hostAt[i - 1])?.let { matchFrom(i - 1, it, ctx) } ?: false
            Comb.DESCENDANT -> { val toHost = hostAt[i - 1]; var p = up(e, toHost); while (p != null) { if (matchFrom(i - 1, p, ctx)) return true; p = up(p, toHost) }; false }
            Comb.SLOT -> e.assignedSlotNode()?.let { matchFrom(i - 1, it, ctx) } ?: false
            Comb.PART -> ((e.treeRoot() as? ShadowRoot)?.host)?.let { matchFrom(i - 1, it, ctx) } ?: false
            Comb.NEXT -> prevElement(e)?.let { matchFrom(i - 1, it, ctx) } ?: false
            Comb.SUBSEQUENT -> { var p = prevElement(e); while (p != null) { if (matchFrom(i - 1, p, ctx)) return true; p = prevElement(p) }; false }
            Comb.NONE -> false
        }
    }

    companion object {
        /** The parent element; across a shadow root to its host only when the compound sought is a `:host` one. */
        private fun up(e: Element, toHost: Boolean): Element? { val p = e.parent; return if (p is Element) p else if (toHost && p is ShadowRoot) p.host else null }
        /** [n] is under (or is) [e] for `:hover` and the like: through the flat tree on a page with shadow DOM. */
        private fun inside(e: Element, n: Element): Boolean = if ((e.document?.shadowCount ?: 0) > 0) e.flatContains(n) else e.contains(n)
        fun prevElement(e: Element): Element? {
            val p = e.parent ?: return null
            val ch = p.children
            for (k in e.indexIn(p) - 1 downTo 0) { val x = ch[k]; if (x is Element) { x.indexHint = k; return x } }
            return null
        }
        fun nextElement(e: Element): Element? {
            val p = e.parent ?: return null
            val ch = p.children
            for (k in e.indexIn(p) + 1 until ch.size) { val x = ch[k]; if (x is Element) { x.indexHint = k; return x } }
            return null
        }
        /** 1-based position of [e] among its element siblings (of its type if [ofType]), counted from the end if [fromEnd]; and how many there are. */
        private fun position(e: Element, ofType: Boolean, fromEnd: Boolean): Int {
            val p = e.parent ?: return 1
            val ch = p.children; val i = e.indexIn(p)
            var n = 1
            if (!fromEnd) { for (k in i - 1 downTo 0) { val x = ch[k]; if (x is Element && (!ofType || x.localName == e.localName)) n++ } }
            else for (k in i + 1 until ch.size) { val x = ch[k]; if (x is Element && (!ofType || x.localName == e.localName)) n++ }
            return n
        }

        fun matchCompound(parts: List<Simple>, e: Element, ctx: MatchContext): Boolean {
            for (pi in parts.indices) {   // indices, not an iterator: this runs for every selector tried on every element
                val p = parts[pi]
                val ok = when (p) {
                    // HTML names are lower case already: the case-insensitive compare only for one of the same length
                    is Simple.Type -> if (e.namespace == Element.HTML_NS) e.localName == p.lower || e.localName.length == p.name.length && e.localName.equals(p.name, ignoreCase = true) else e.localName == p.name
                    is Simple.Universal -> true   // `is`: an equality test here would call the data classes' equals for every part
                    is Simple.Id -> e.id == p.id
                    is Simple.Class -> p.cls in e.classList
                    is Simple.Attr -> matchAttr(p, e)
                    is Simple.Pseudo -> matchPseudo(p, e, ctx)
                    is Simple.PseudoElement -> true
                }
                if (!ok) return false
            }
            return true
        }

        /** Whether the space-separated [v] has the word [t] (what `v.split(' ', '\t', '\n').contains(t)` said, without the list). */
        private fun hasToken(v: String, t: String): Boolean {
            for (c in t) if (c == ' ' || c == '\t' || c == '\n') return false
            var from = 0
            while (true) {
                val i = v.indexOf(t, from); if (i < 0) return false
                val e = i + t.length
                if ((i == 0 || v[i - 1].let { it == ' ' || it == '\t' || it == '\n' }) && (e == v.length || v[e].let { it == ' ' || it == '\t' || it == '\n' })) return true
                from = i + 1
            }
        }

        private fun matchAttr(p: Simple.Attr, e: Element): Boolean {
            val v0 = e.getAttribute(p.name) ?: return false
            val op = p.op ?: return true
            var v = v0; var t = p.value
            if (p.ci) { v = v.lowercase(); t = t.lowercase() }
            return when (op) {
                "=" -> v == t
                "~=" -> t.isNotEmpty() && hasToken(v, t)
                "|=" -> v == t || v.startsWith("$t-")
                "^=" -> t.isNotEmpty() && v.startsWith(t)
                "$=" -> t.isNotEmpty() && v.endsWith(t)
                "*=" -> t.isNotEmpty() && v.contains(t)
                else -> false
            }
        }

        private fun matchPseudo(p: Simple.Pseudo, e: Element, ctx: MatchContext): Boolean = when (p.name) {
            "root" -> e.parent is app.palladium.engine.dom.Document
            "first-child" -> prevElement(e) == null
            "last-child" -> nextElement(e) == null
            "only-child" -> prevElement(e) == null && nextElement(e) == null
            "first-of-type" -> position(e, true, false) == 1
            "last-of-type" -> position(e, true, true) == 1
            "only-of-type" -> position(e, true, false) == 1 && position(e, true, true) == 1
            "nth-child" -> nth(p, position(e, false, false))
            "nth-last-child" -> nth(p, position(e, false, true))
            "nth-of-type" -> nth(p, position(e, true, false))
            "nth-last-of-type" -> nth(p, position(e, true, true))
            "empty" -> { var empty = true; val ch = e.children; for (k in ch.indices) { val c = ch[k]; if (c is Element || (c is app.palladium.engine.dom.Text && c.data.isNotEmpty())) { empty = false; break } }; empty }
            "not" -> p.inner?.let { l -> var none = true; for (k in l.indices) if (l[k].matches(e, ctx)) { none = false; break }; none } ?: true
            "is", "where", "matches", "-webkit-any", "-moz-any" -> p.inner?.let { l -> var any = false; for (k in l.indices) if (l[k].matches(e, ctx)) { any = true; break }; any } ?: false
            "has" -> p.inner?.any { s -> val c = ctx.withoutAncestors(); c.has?.let { m -> m.descendantMatches(s, e, c) } ?: e.descendants().any { s.matches(it, c) } } ?: false
            "link", "any-link" -> e.isHtml("a", "area") && e.hasAttribute("href")
            "checked" -> e.isHtml("input") && (e.checked ?: e.hasAttribute("checked")) || e.isHtml("option") && e.hasAttribute("selected")
            "disabled" -> e.isHtml("input", "button", "select", "textarea", "fieldset") && e.hasAttribute("disabled")
            "enabled" -> e.isHtml("input", "button", "select", "textarea") && !e.hasAttribute("disabled")
            "required" -> e.isHtml("input", "select", "textarea") && e.hasAttribute("required")
            "optional" -> e.isHtml("input", "select", "textarea") && !e.hasAttribute("required")
            "read-only" -> !(e.isHtml("input", "textarea") && !e.hasAttribute("readonly") && !e.hasAttribute("disabled"))
            "read-write" -> e.isHtml("input", "textarea") && !e.hasAttribute("readonly") && !e.hasAttribute("disabled")
            "placeholder-shown" -> e.isHtml("input", "textarea") && e.hasAttribute("placeholder") && (e.formValue ?: e.getAttribute("value") ?: "").isEmpty()
            "hover" -> ctx.hover === e || ctx.hover?.let { inside(e, it) } == true
            "active" -> ctx.active === e || ctx.active?.let { inside(e, it) } == true
            "focus" -> ctx.focus === e
            "focus-within" -> ctx.focus?.let { inside(e, it) } == true
            "host" -> ctx.scope?.host === e && (p.inner == null || p.inner.any { it.matches(e, ctx) })
            "host-context" -> ctx.scope?.host === e && p.inner != null && run { var x: app.palladium.engine.dom.Node? = e; var ok = false; while (x != null) { if (x is Element && p.inner.any { it.matches(x as Element, ctx) }) { ok = true; break }; x = x.composedParent() }; ok }
            "-slotted" -> e.assignedSlotNode() != null && (p.inner?.any { it.matches(e, ctx) } ?: true)
            "-part" -> p.arg != null && e.getAttribute("part")?.let { v -> p.arg.split(' ', '\t', '\n').filter { it.isNotEmpty() }.all { n -> hasToken(v, n) } } == true
            "focus-visible" -> ctx.focus === e
            "visited", "target", "fullscreen", "modal", "indeterminate", "autofill", "-webkit-autofill" -> false
            "defined" -> e.namespace != Element.HTML_NS || e.customState == 1 || !app.palladium.engine.dom.CustomNames.isValid(e.localName)
            "dir", "lang" -> true
            else -> false
        }
        private fun nth(p: Simple.Pseudo, idx: Int): Boolean {
            val a = p.a; val b = p.b
            val ok = if (a == 0) idx == b else { val n = (idx - b); n % a == 0 && n / a >= 0 }
            return if (p.inner != null) ok else ok
        }
    }
}

/**
 * Dynamic state that influences selector matching; [has] remembers `:has()` answers while the DOM stays the same (one style pass);
 * [ancestors] holds the ancestors of the element a style pass is at (used only for that element: see [AncestorFilter.top]).
 */
class MatchContext(val hover: Element? = null, val active: Element? = null, val focus: Element? = null, val has: HasMemo? = null, val ancestors: AncestorFilter? = null) {
    private var plain: MatchContext? = null
    /** The shadow root whose stylesheet's rule is being matched: `:host` is the element that has it. Null for the document's own rules. */
    @JvmField var scope: ShadowRoot? = null
    private var scoped: java.util.IdentityHashMap<ShadowRoot, MatchContext>? = null
    /** This context for rules of [root]'s sheets (a copy sharing the pass's memo and filter; the shared [NONE] is never changed). */
    @Synchronized fun scoped(root: ShadowRoot?): MatchContext {
        if (root === scope) return this
        // NONE is a process-wide static: caching a context per shadow root in it would keep every shadow root (its document, its page) alive forever
        if (this === NONE) return if (root == null) this else MatchContext(hover, active, focus, has, ancestors).also { it.scope = root }
        val m = scoped ?: java.util.IdentityHashMap<ShadowRoot, MatchContext>().also { scoped = it }
        return m.getOrPut(root ?: return base()) { MatchContext(hover, active, focus, has, ancestors).also { it.scope = root } }
    }
    private fun base(): MatchContext = if (scope == null) this else MatchContext(hover, active, focus, has, ancestors)
    fun withoutAncestors(): MatchContext = if (ancestors == null) this else plain ?: MatchContext(hover, active, focus, has).also { plain = it }
    companion object { val NONE = MatchContext() }
}

/**
 * The ids, classes and type names of the ancestors of the element a style pass is styling, as counts in a small hash table (a counting
 * Bloom filter, as browsers keep): a selector whose ancestor compounds name one that isn't there can't match ([Selector.matches]).
 * Answers only for [top], the element whose ancestors were pushed; matching anything else (`:has()` arguments) ignores it.
 */
class AncestorFilter {
    private val counts = IntArray(SIZE)
    private val keys = ArrayList<IntArray>()
    /** The element being styled: its ancestors are in the filter. */
    @JvmField var top: Element? = null
    fun mayContain(k: Int) = counts[k and MASK] > 0
    fun push(e: Element) {
        val cl = e.classList
        val ks = IntArray(cl.size + (if (e.id.isNotEmpty()) 1 else 0) + 2)
        var n = 0
        ks[n++] = key(e.localName, 3); ks[n++] = if (e.namespace == Element.HTML_NS) ks[0] else key(e.localName.lowercase(), 3)
        if (e.id.isNotEmpty()) ks[n++] = key(e.id, 1)
        for (c in cl) ks[n++] = key(c, 2)
        for (k in ks) counts[k and MASK]++
        keys.add(ks)
    }
    fun pop() { for (k in keys.removeAt(keys.size - 1)) counts[k and MASK]-- }
    companion object {
        private const val SIZE = 1 shl 12; private const val MASK = SIZE - 1
        /** [kind]: 1 id, 2 class, 3 type name. */
        fun key(s: String, kind: Int): Int { var h = s.hashCode() * 31 + kind; h = h xor (h ushr 16); h *= 0x45d9f3b; return h xor (h ushr 16) }
    }
}

/** For each `:has()` argument, whether some descendant of an element matches it: each subtree is searched once per pass, not once per ancestor tested. */
class HasMemo {
    private val memo = java.util.IdentityHashMap<Selector, java.util.IdentityHashMap<Element, Boolean>>()
    fun descendantMatches(s: Selector, e: Element, ctx: MatchContext): Boolean {
        val m = memo.getOrPut(s) { java.util.IdentityHashMap() }
        m[e]?.let { return it }
        var r = false
        for (c in e.children) if (c is Element && (s.matches(c, ctx) || descendantMatches(s, c, ctx))) { r = true; break }
        m[e] = r
        return r
    }
    /** Take out [e]'s answers (they may change), returning them as (argument, answer) pairs. */
    fun forget(e: Element): List<Pair<Selector, Boolean>> {
        var out: ArrayList<Pair<Selector, Boolean>>? = null
        for ((s, m) in memo) m.remove(e)?.let { (out ?: ArrayList<Pair<Selector, Boolean>>().also { out = it }).add(s to it) }
        return out ?: emptyList()
    }
    val isEmpty get() = memo.isEmpty()
}
