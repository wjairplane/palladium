package app.palladium.engine.css

import app.palladium.engine.dom.Element

enum class Comb { NONE, DESCENDANT, CHILD, NEXT, SUBSEQUENT }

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

    fun matches(e: Element, ctx: MatchContext = MatchContext.NONE): Boolean = matchFrom(compounds.size - 1, e, ctx)

    private fun matchFrom(i: Int, e: Element, ctx: MatchContext): Boolean {
        val c = compounds[i]
        if (!matchCompound(c.parts, e, ctx)) return false
        if (i == 0) return true
        return when (c.comb) {
            Comb.CHILD -> (e.parent as? Element)?.let { matchFrom(i - 1, it, ctx) } ?: false
            Comb.DESCENDANT -> { var p = e.parent as? Element; while (p != null) { if (matchFrom(i - 1, p, ctx)) return true; p = p.parent as? Element }; false }
            Comb.NEXT -> prevElement(e)?.let { matchFrom(i - 1, it, ctx) } ?: false
            Comb.SUBSEQUENT -> { var p = prevElement(e); while (p != null) { if (matchFrom(i - 1, p, ctx)) return true; p = prevElement(p) }; false }
            Comb.NONE -> false
        }
    }

    companion object {
        fun prevElement(e: Element): Element? {
            val p = e.parent ?: return null
            val i = p.children.indexOf(e)
            for (k in i - 1 downTo 0) (p.children[k] as? Element)?.let { return it }
            return null
        }
        fun nextElement(e: Element): Element? {
            val p = e.parent ?: return null
            val i = p.children.indexOf(e)
            for (k in i + 1 until p.children.size) (p.children[k] as? Element)?.let { return it }
            return null
        }

        fun matchCompound(parts: List<Simple>, e: Element, ctx: MatchContext): Boolean {
            for (p in parts) {
                val ok = when (p) {
                    is Simple.Type -> if (e.namespace == Element.HTML_NS) e.localName == p.lower || e.localName.equals(p.name, ignoreCase = true) else e.localName == p.name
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

        private fun matchAttr(p: Simple.Attr, e: Element): Boolean {
            val v0 = e.getAttribute(p.name) ?: return false
            val op = p.op ?: return true
            var v = v0; var t = p.value
            if (p.ci) { v = v.lowercase(); t = t.lowercase() }
            return when (op) {
                "=" -> v == t
                "~=" -> t.isNotEmpty() && v.split(' ', '\t', '\n').contains(t)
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
            "first-of-type" -> siblings(e).takeWhile { it !== e }.none { it.localName == e.localName }
            "last-of-type" -> siblings(e).dropWhile { it !== e }.drop(1).none { it.localName == e.localName }
            "only-of-type" -> siblings(e).count { it.localName == e.localName } == 1
            "nth-child" -> nth(p, siblings(e).indexOf(e) + 1)
            "nth-last-child" -> nth(p, siblings(e).let { it.size - it.indexOf(e) })
            "nth-of-type" -> nth(p, siblings(e).filter { it.localName == e.localName }.indexOf(e) + 1)
            "nth-last-of-type" -> nth(p, siblings(e).filter { it.localName == e.localName }.let { it.size - it.indexOf(e) })
            "empty" -> e.children.none { it is Element || (it is app.palladium.engine.dom.Text && it.data.isNotEmpty()) }
            "not" -> p.inner?.none { it.matches(e, ctx) } ?: true
            "is", "where", "matches", "-webkit-any", "-moz-any" -> p.inner?.any { it.matches(e, ctx) } ?: false
            "has" -> p.inner?.any { s -> ctx.has?.let { m -> m.descendantMatches(s, e, ctx) } ?: e.descendants().any { s.matches(it, ctx) } } ?: false
            "link", "any-link" -> e.isHtml("a", "area") && e.hasAttribute("href")
            "checked" -> e.isHtml("input") && (e.checked ?: e.hasAttribute("checked")) || e.isHtml("option") && e.hasAttribute("selected")
            "disabled" -> e.isHtml("input", "button", "select", "textarea", "fieldset") && e.hasAttribute("disabled")
            "enabled" -> e.isHtml("input", "button", "select", "textarea") && !e.hasAttribute("disabled")
            "required" -> e.isHtml("input", "select", "textarea") && e.hasAttribute("required")
            "optional" -> e.isHtml("input", "select", "textarea") && !e.hasAttribute("required")
            "read-only" -> !(e.isHtml("input", "textarea") && !e.hasAttribute("readonly") && !e.hasAttribute("disabled"))
            "read-write" -> e.isHtml("input", "textarea") && !e.hasAttribute("readonly") && !e.hasAttribute("disabled")
            "placeholder-shown" -> e.isHtml("input", "textarea") && e.hasAttribute("placeholder") && (e.formValue ?: e.getAttribute("value") ?: "").isEmpty()
            "hover" -> ctx.hover === e || ctx.hover?.let { e.contains(it) } == true
            "active" -> ctx.active === e || ctx.active?.let { e.contains(it) } == true
            "focus" -> ctx.focus === e
            "focus-within" -> ctx.focus?.let { e.contains(it) } == true
            "focus-visible" -> ctx.focus === e
            "visited", "target", "fullscreen", "modal", "indeterminate", "autofill", "-webkit-autofill" -> false
            "defined" -> true
            "dir", "lang" -> true
            else -> false
        }
        private fun siblings(e: Element): List<Element> = (e.parent?.children?.filterIsInstance<Element>()) ?: listOf(e)
        private fun nth(p: Simple.Pseudo, idx: Int): Boolean {
            val a = p.a; val b = p.b
            val ok = if (a == 0) idx == b else { val n = (idx - b); n % a == 0 && n / a >= 0 }
            return if (p.inner != null) ok else ok
        }
    }
}

/** Dynamic state that influences selector matching; [has] remembers `:has()` answers while the DOM stays the same (one style pass). */
class MatchContext(val hover: Element? = null, val active: Element? = null, val focus: Element? = null, val has: HasMemo? = null) {
    companion object { val NONE = MatchContext() }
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
