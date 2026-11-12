package app.palladium.engine.css

import app.palladium.engine.dom.*

object MediaEval {
    fun matches(query: String, env: Env): Boolean {
        val q = query.trim().lowercase()
        if (q.isEmpty() || q == "all") return true
        // a query that doesn't parse or names an unknown feature is "not all": false even under `not`
        return TopLevel.splitComma(q).any { MediaQueries.item(it.trim()) != null && single(it.trim(), env) }
    }

    private fun single(q0: String, env: Env): Boolean {
        var q = q0
        var neg = false
        if (q.startsWith("not ")) { neg = true; q = q.substring(4).trim() }
        if (q.startsWith("only ")) q = q.substring(5).trim()
        var type = true
        val conds = ArrayList<String>()
        var rest = q
        val m = Regex("^([a-z-]+)\\s*").find(rest)
        if (m != null && m.groupValues[1] !in setOf("and", "or", "not")) {
            type = when (m.groupValues[1]) { "screen", "all" -> true; "print", "speech", "tty", "tv", "projection", "handheld", "braille", "embossed", "aural" -> false; else -> false }
            rest = rest.substring(m.range.last + 1).trim()
            if (rest.startsWith("and ")) rest = rest.substring(4)
        }
        var ok = type
        if (rest.isNotEmpty()) {
            // split on top-level " and " / " or "
            val items = splitLogic(rest)
            ok = ok && evalItems(items, env)
        }
        return ok != neg
    }

    private fun splitLogic(s: String): List<String> {
        val out = ArrayList<String>(); var depth = 0; var st = 0; var i = 0
        while (i < s.length) {
            if (s[i] == '(') depth++ else if (s[i] == ')') depth--
            else if (depth == 0 && s.startsWith(" and ", i)) { out.add(s.substring(st, i).trim()); out.add("and"); i += 4; st = i + 1 }
            else if (depth == 0 && s.startsWith(" or ", i)) { out.add(s.substring(st, i).trim()); out.add("or"); i += 3; st = i + 1 }
            i++
        }
        out.add(s.substring(minOf(st, s.length)).trim())
        return out
    }

    private fun evalItems(items: List<String>, env: Env): Boolean {
        var result = cond(items[0], env)
        var i = 1
        while (i + 1 < items.size) {
            val op = items[i]; val v = cond(items[i + 1], env)
            result = if (op == "and") result && v else result || v
            i += 2
        }
        return result
    }

    private fun cond(c0: String, env: Env): Boolean {
        var c = c0.trim()
        if (c.startsWith("not ")) return !cond(c.substring(4), env)
        if (!c.startsWith("(")) return false
        c = c.substring(1, c.lastIndexOf(')')).trim()
        if (c.startsWith("(") || c.startsWith("not ")) return evalItems(splitLogic(c), env)
        // range syntax: width >= 600px, 400px <= width <= 800px
        val range = Regex("^(?:(.+?)\\s*(<=|>=|<|>|=)\\s*)?(width|height|aspect-ratio|resolution|device-width|device-height|device-aspect-ratio|color|monochrome|color-index)\\s*(?:(<=|>=|<|>|=)\\s*(.+))?$").find(c)
        if (range != null && (range.groupValues[1].isNotEmpty() || range.groupValues[5].isNotEmpty())) {
            val feat = range.groupValues[3]
            val cur = featureValue(feat, env)
            var ok = true
            if (range.groupValues[1].isNotEmpty()) ok = ok && cmp(cur, parseFor(feat, range.groupValues[1], env), flip(range.groupValues[2]))
            if (range.groupValues[5].isNotEmpty()) ok = ok && cmp(cur, parseFor(feat, range.groupValues[5], env), range.groupValues[4])
            return ok
        }
        val name = c.substringBefore(':').trim()
        val value = if (c.contains(':')) c.substringAfter(':').trim() else null
        return when (name) {
            "width" -> value?.let { env.vw == parseNum(it, env) } ?: true
            "min-width" -> env.vw >= parseNum(value!!, env)
            "max-width" -> env.vw <= parseNum(value!!, env)
            "height" -> value?.let { env.vh == parseNum(it, env) } ?: true
            "min-height" -> env.vh >= parseNum(value!!, env)
            "max-height" -> env.vh <= parseNum(value!!, env)
            "min-aspect-ratio" -> env.vw / env.vh >= ratio(value!!)
            "max-aspect-ratio" -> env.vw / env.vh <= ratio(value!!)
            "aspect-ratio" -> value?.let { Math.abs(env.vw / env.vh - ratio(it)) < 0.01 } ?: true
            "orientation" -> if (value == "portrait") env.vh >= env.vw else env.vw > env.vh
            "prefers-color-scheme" -> value == (if (env.darkMode) "dark" else "light")
            "prefers-reduced-motion" -> value == "no-preference"
            "prefers-contrast" -> value == "no-preference"
            "prefers-reduced-transparency" -> value == "no-preference"
            "hover", "any-hover" -> value == "none"                    // touch device: no hover; `(hover)` alone is false
            "pointer", "any-pointer" -> value == null || value == "coarse"
            "min-resolution" -> env.resolution >= resNum(value!!)
            "max-resolution" -> env.resolution <= resNum(value!!)
            "resolution" -> value?.let { env.resolution == resNum(it) } ?: true
            "device-width" -> value?.let { env.deviceW == parseNum(it, env) } ?: true
            "min-device-width" -> env.deviceW >= parseNum(value!!, env)
            "max-device-width" -> env.deviceW <= parseNum(value!!, env)
            "device-height" -> value?.let { env.deviceH == parseNum(it, env) } ?: true
            "min-device-height" -> env.deviceH >= parseNum(value!!, env)
            "max-device-height" -> env.deviceH <= parseNum(value!!, env)
            "device-aspect-ratio" -> value?.let { Math.abs(env.deviceW / env.deviceH - ratio(it)) < 0.01 } ?: true
            "min-device-aspect-ratio" -> env.deviceW / env.deviceH >= ratio(value!!)
            "max-device-aspect-ratio" -> env.deviceW / env.deviceH <= ratio(value!!)
            "-webkit-device-pixel-ratio", "-moz-device-pixel-ratio" -> value?.let { env.resolution == it.toDouble() } ?: true
            "-webkit-min-device-pixel-ratio", "min--moz-device-pixel-ratio" -> env.resolution >= value!!.toDouble()
            "-webkit-max-device-pixel-ratio", "max--moz-device-pixel-ratio" -> env.resolution <= value!!.toDouble()
            "color" -> value?.let { it.toIntOrNull() == 8 } ?: true
            "min-color" -> 8 >= value!!.toInt()
            "max-color" -> 8 <= value!!.toInt()
            "color-index" -> value == "0"
            "min-color-index" -> value!!.toInt() == 0
            "max-color-index" -> true
            "min-monochrome" -> value!!.toInt() == 0
            "max-monochrome" -> true
            "scan" -> value == "progressive"
            "overflow-block", "overflow-inline" -> value == "scroll"
            "dynamic-range", "video-dynamic-range" -> value == "standard"
            "prefers-reduced-data" -> value == "no-preference"
            "color-gamut" -> value == null || value == "srgb"
            "display-mode" -> value == "browser"
            "forced-colors", "inverted-colors" -> value == "none"
            "scripting" -> value == (if (env.scripting) "enabled" else "none")
            "update" -> value == null || value == "fast"
            "grid" -> value == "0"
            "monochrome" -> value == "0"
            else -> false
        }
    }
    private fun flip(op: String) = when (op) { "<" -> ">"; ">" -> "<"; "<=" -> ">="; ">=" -> "<="; else -> op }
    private fun cmp(a: Double, b: Double, op: String) = when (op) { "<" -> a < b; ">" -> a > b; "<=" -> a <= b; ">=" -> a >= b; else -> a == b }
    private fun featureValue(f: String, env: Env) = when (f) {
        "width" -> env.vw; "height" -> env.vh; "aspect-ratio" -> env.vw / env.vh; "device-width" -> env.deviceW; "device-height" -> env.deviceH
        "device-aspect-ratio" -> env.deviceW / env.deviceH; "color" -> 8.0; "monochrome", "color-index" -> 0.0; else -> env.resolution
    }
    private fun parseFor(f: String, s: String, env: Env) = when (f) { "resolution" -> resNum(s); "color", "monochrome", "color-index" -> s.trim().toDoubleOrNull() ?: 0.0; else -> parseNum(s, env) }
    private fun ratio(s: String): Double { val p = s.split('/'); return p[0].trim().toDouble() / (p.getOrNull(1)?.trim()?.toDouble() ?: 1.0) }
    private fun resNum(s: String): Double { val t = s.trim().lowercase(); return when { t.endsWith("dppx") -> t.dropLast(4).toDouble(); t.endsWith("x") -> t.dropLast(1).toDouble(); t.endsWith("dpi") -> t.dropLast(3).toDouble() / 96; else -> t.toDoubleOrNull() ?: 1.0 } }
    private fun parseNum(s: String, env: Env): Double {
        val t = s.trim()
        if (t.contains('/')) return ratio(t)
        return LenParser.parse(t, UnitCtx(16.0, 16.0, env.vw, env.vh), true)?.resolve(0.0) ?: t.toDoubleOrNull() ?: 0.0
    }
}

private class Indexed(val sel: Selector, val rule: StyleRule, val origin: Int, val seq: Int)

class StyleEngine(var env: Env) {
    /** Rules by the key of their last compound; those for pseudo-elements apart, so an element's own pass never scans them and its `::before`/`::after` passes scan only them. */
    private class Index { val byId = HashMap<String, ArrayList<Indexed>>(); val byClass = HashMap<String, ArrayList<Indexed>>(); val byTag = HashMap<String, ArrayList<Indexed>>(); val universal = ArrayList<Indexed>(); var size = 0 }
    private val main = Index(); private val pseudos = Index()
    /** Pseudo-element styles by element: (pseudo, parent style, result), for the parent style they were computed under. */
    private val pseudoMemo = java.util.IdentityHashMap<Element, ArrayList<Any?>>()
    private var seq = 0
    val keyframes = HashMap<String, KeyframesRule>()
    val fontFaces = ArrayList<FontFaceRule>()
    var ctx: MatchContext = MatchContext.NONE
    private val imports = ArrayList<ImportRule>()

    init { add(UserAgent.sheet, 0) }

    /** origin: 0 = UA, 1 = author. */
    fun add(sheet: Stylesheet, origin: Int, media: String = "") {
        if (media.isNotBlank() && !MediaEval.matches(media, env)) return
        addRules(sheet.rules, origin)
    }

    private fun addRules(rules: List<Rule>, origin: Int) {
        for (r in rules) when (r) {
            is StyleRule -> for (s in r.selectors) index(Indexed(s, r, origin, seq++))
            is MediaRule -> if (MediaEval.matches(r.query, env)) addRules(r.rules, origin)
            is SupportsRule -> if (supports(r.cond)) addRules(r.rules, origin)
            is LayerRule -> addRules(r.rules, origin)
            is FontFaceRule -> fontFaces.add(r)
            is KeyframesRule -> keyframes[r.name] = r
            is ImportRule -> imports.add(r)
        }
    }

    fun pendingImports(): List<ImportRule> = imports.toList().also { imports.clear() }

    private fun supports(c: String): Boolean {
        val t = c.trim().lowercase()
        if (t.startsWith("not ")) return !supports(t.substring(4))
        if (t.startsWith("selector(")) return true
        val parts = Regex("\\(\\s*([a-z-]+)\\s*:\\s*([^)]*(?:\\([^)]*\\)[^)]*)*)\\)").findAll(t).toList()
        if (parts.isEmpty()) return false
        val ok = parts.map { m -> val p = m.groupValues[1]; p in KNOWN_PROPS || p.startsWith("--") || Shorthands.isShorthand(p) }
        return if (t.contains(" or ")) ok.any { it } else ok.all { it }
    }

    /** What the indexed selectors look at besides an element and its ancestors, for [restyle]: siblings before it, siblings after it, descendants. */
    var siblingSensitive = false; private set
    var lastSensitive = false; private set
    var nthLastSensitive = false; private set
    /** `:has()` in the compound an element is matched as (its style then depends on its descendants), or in one for its ancestors or siblings. */
    var hasInSubject = false; private set
    var hasInAncestor = false; private set
    private fun noteSelector(x: Selector, subject: Boolean = true) {
        for ((i, c) in x.compounds.withIndex()) {
            val isSubject = subject && i == x.compounds.size - 1
            if (c.comb == Comb.NEXT || c.comb == Comb.SUBSEQUENT) siblingSensitive = true
            for (p in c.parts) if (p is Simple.Pseudo) {
                when (p.name) {
                    "first-child", "nth-child", "first-of-type", "nth-of-type" -> siblingSensitive = true
                    "last-child", "only-child", "last-of-type", "only-of-type" -> lastSensitive = true
                    "nth-last-child", "nth-last-of-type" -> nthLastSensitive = true
                    "has" -> if (isSubject) hasInSubject = true else hasInAncestor = true
                }
                if (p.name != "has") p.inner?.forEach { noteSelector(it, isSubject) }
            }
        }
    }

    private fun index(ix: Indexed) {
        noteSelector(ix.sel)
        val t = if (ix.sel.pseudoElement != null) pseudos else main
        t.size++
        val byId = t.byId; val byClass = t.byClass; val byTag = t.byTag; val universal = t.universal
        val last = ix.sel.compounds.last().parts
        val id = last.filterIsInstance<Simple.Id>().firstOrNull()
        if (id != null) { byId.getOrPut(id.id) { ArrayList() }.add(ix); return }
        val cls = last.filterIsInstance<Simple.Class>().firstOrNull()
        if (cls != null) { byClass.getOrPut(cls.cls) { ArrayList() }.add(ix); return }
        val tag = last.filterIsInstance<Simple.Type>().firstOrNull()
        if (tag != null) { byTag.getOrPut(tag.name.lowercase()) { ArrayList() }.add(ix); return }
        universal.add(ix)
    }

    private class Match(val decl: Declaration, val origin: Int, val spec: Int, val order: Int, val important: Boolean)

    /** The rules whose selectors match [e] (as [pseudo]), into [out]: what its style is built from, besides hints and inline style. */
    private fun collectRules(e: Element, pseudo: String?, out: ArrayList<Indexed>) {
        val t = if (pseudo == null) main else pseudos
        if (t.size == 0) return
        fun consider(list: List<Indexed>?) {
            if (list == null) return
            for (ix in list) if (ix.sel.pseudoElement == pseudo && ix.sel.matches(e, ctx)) out.add(ix)
        }
        if (e.id.isNotEmpty()) consider(t.byId[e.id])
        for (c in e.classList) consider(t.byClass[c])
        consider(t.byTag[e.localName]); if (e.namespace != Element.HTML_NS) consider(t.byTag[e.localName.lowercase()])
        consider(t.universal)
    }

    private fun matchesOf(rules: List<Indexed>, hints: List<Declaration>, inlineStyle: List<Declaration>?): List<Match> {
        val out = ArrayList<Match>()
        for (ix in rules) for (d in ix.rule.decls) out.add(Match(d, ix.origin, ix.sel.specificity, ix.seq, d.important))
        for (d in hints) out.add(Match(d, 1, -1, -1, false))
        inlineStyle?.forEach { out.add(Match(it, 1, Int.MAX_VALUE, Int.MAX_VALUE, it.important)) }
        return out
    }

    /** Compute style for [e]; [parent] is the parent's computed style (or null for root). */
    fun compute(e: Element, parent: ComputedStyle?, pseudo: String? = null): ComputedStyle? {
        if (pseudo == null) return computeStyle(e, parent, null)
        if (pseudos.size == 0) return null
        // kept with the engine, so a layout that reuses the styles of the last one (see StyleCache) also reuses these
        val memo = pseudoMemo.getOrPut(e) { ArrayList(3) }
        var i = 0
        while (i < memo.size) { if (memo[i] == pseudo && memo[i + 1] === parent) return memo[i + 2] as ComputedStyle?; i += 3 }
        val r = computeStyle(e, parent, pseudo)
        i = 0; while (i < memo.size) { if (memo[i] == pseudo) { memo[i + 1] = parent; memo[i + 2] = r; return r }; i += 3 }
        memo.add(pseudo); memo.add(parent); memo.add(r)
        return r
    }

    /**
     * Style sharing: a style is a function of the matched rules, the presentational hints, the inline style and the parent's style,
     * so elements alike in all four (list items, links in one paragraph, table cells, cousins under shared parents) get one object,
     * built once. The root and body are never shared: their overflow is changed after the pass (see Pipeline.propagateOverflow).
     */
    private class ShareKey(val parent: ComputedStyle?, val pseudo: String?, val rules: IntArray, val hints: List<Declaration>, val inline: String?) {
        private val h: Int = run {
            var x = (parent?.uid ?: 0) * 31 + (pseudo?.hashCode() ?: 0)
            for (r in rules) x = x * 31 + r
            for (d in hints) x = x * 31 + d.prop.hashCode() * 7 + d.value.hashCode()
            x * 31 + (inline?.hashCode() ?: 0)
        }
        override fun hashCode() = h
        override fun equals(other: Any?): Boolean {
            if (other !is ShareKey || other.h != h || other.parent !== parent || other.pseudo != pseudo || other.inline != inline || !rules.contentEquals(other.rules) || other.hints.size != hints.size) return false
            for (i in hints.indices) { val a = hints[i]; val b = other.hints[i]; if (a.prop != b.prop || a.value != b.value || a.important != b.important) return false }
            return true
        }
    }
    private val shared = HashMap<ShareKey, ComputedStyle>()
    private val ruleBuf = ArrayList<Indexed>()
    /** Inline `style` attributes parsed once per text. */
    private val inlineParsed = HashMap<String, List<Declaration>>()
    /** Elements given a shared style (a diagnostic). */
    var sharedHits = 0L; private set

    private fun computeStyle(e: Element, parent: ComputedStyle?, pseudo: String?): ComputedStyle? {
        val styleAttr = if (pseudo == null) e.getAttribute("style") else null
        val inline = styleAttr?.let { a -> inlineParsed[a] ?: CssParser.parseDeclarations(a).also { if (inlineParsed.size > 4000) inlineParsed.clear(); inlineParsed[a] = it } }
        val rules = ruleBuf; rules.clear()
        try { collectRules(e, pseudo, rules) } catch (x: Throwable) { rules.clear(); throw x }
        val hints = if (pseudo == null) PresentationalHints.declarations(e) else emptyList()
        if (pseudo != null && rules.isEmpty()) return null
        val shareable = parent != null && !(e.localName == "body" && e.parent?.parent is Document)
        val ids = IntArray(rules.size) { rules[it].seq }.also { it.sort() }
        val key = if (shareable) ShareKey(parent, pseudo, ids, hints, styleAttr) else null
        if (key != null) shared[key]?.let { sharedHits++; return if (it === NO_STYLE) null else it }
        val r = buildStyle(e, parent, pseudo, matchesOf(ArrayList(rules), hints, inline))
        if (key != null) { if (shared.size > MAX_SHARED) shared.clear(); shared[key] = r ?: NO_STYLE }
        return r
    }

    private fun buildStyle(e: Element, parent: ComputedStyle?, pseudo: String?, matches: List<Match>): ComputedStyle? {
        if (pseudo != null && matches.isEmpty()) return null
        // sort: normal before important; within, origin then specificity then order
        val sorted = matches.sortedWith(compareBy<Match>({ if (it.important) (if (it.origin == 0) 1 else 3) else (if (it.origin == 0) 0 else 2) }, { it.spec }, { it.order }))
        // the parent's custom properties are shared unless this element declares its own (copying them per element was a hot spot)
        var custom: Map<String, String> = parent?.customProps ?: emptyMap()
        if (sorted.any { it.decl.prop.startsWith("--") }) { val m = HashMap(custom); for (x in sorted) if (x.decl.prop.startsWith("--")) m[x.decl.prop] = x.decl.value; custom = m }
        val longs = LinkedHashMap<String, String>()
        for (m in sorted) {
            val p = m.decl.prop
            if (p.startsWith("--")) continue
            var v = m.decl.value
            if (v.contains("var(")) v = substituteVars(v, custom, 0) ?: continue
            if (pseudo != null || true) Shorthands.expand(p, v, longs)
        }
        // keywords
        val parentRaw = parent?.raw ?: emptyMap()
        val it = longs.entries.iterator()
        val resolved = LinkedHashMap<String, String>()
        for ((k, v0) in longs) {
            when (v0.trim().lowercase()) {
                "inherit" -> parentRaw[k]?.let { resolved[k] = it }
                "initial", "revert", "revert-layer" -> {}
                "unset" -> if (k in StyleBuilder.INHERITED) {} else {}
                else -> resolved[k] = v0
            }
        }
        // inherit generic (untyped) inherited properties
        for (k in INHERIT_RAW) if (k !in resolved) parentRaw[k]?.let { resolved[k] = it }
        if (pseudo == "before" || pseudo == "after") {
            val c = resolved["content"] ?: return null
            if (c == "none" || c == "normal") return null
            if (!resolved.containsKey("display")) resolved["display"] = "inline"
        }
        // currentcolor-aware fixups happen in StyleBuilder
        return StyleBuilder.build(resolved, parent, env, custom)
    }

    private fun substituteVars(v: String, custom: Map<String, String>, depth: Int): String? {
        if (depth > 16) return null
        var s = v
        var guard = 0
        while (true) {
            val i = s.indexOf("var(")
            if (i < 0) return s
            if (guard++ > 64) return null
            var d = 0; var j = i + 3
            while (j < s.length) { if (s[j] == '(') d++ else if (s[j] == ')') { d--; if (d == 0) break }; j++ }
            if (j >= s.length) return null
            val inner = s.substring(i + 4, j)
            val comma = topComma(inner)
            val name = (if (comma >= 0) inner.substring(0, comma) else inner).trim()
            val fallback = if (comma >= 0) inner.substring(comma + 1).trim() else null
            var rep = custom[name]
            if (rep != null && rep.contains("var(")) rep = substituteVars(rep, custom, depth + 1)
            if (rep == null) { rep = fallback?.let { if (it.contains("var(")) substituteVars(it, custom, depth + 1) else it } ?: return null }
            s = s.substring(0, i) + rep.trim() + s.substring(j + 1)
        }
    }
    private fun topComma(s: String): Int { var d = 0; for ((i, c) in s.withIndex()) { if (c == '(') d++ else if (c == ')') d-- else if (c == ',' && d == 0) return i }; return -1 }

    /** Compute styles for an entire document tree. */
    fun computeTree(doc: Document): MutableMap<Element, ComputedStyle> {
        shared.clear()
        val map = java.util.IdentityHashMap<Element, ComputedStyle>()
        // the DOM doesn't change during one pass: `:has()` answers are remembered for it
        val base = ctx
        val memo = HasMemo(); hasMemo = memo
        val f = AncestorFilter()
        ctx = MatchContext(base.hover, base.active, base.focus, memo, f)
        try { computeTreeInto(doc, map, f) } finally { ctx = base }
        return map
    }
    /**
     * Styles for [doc] after [changes], given [old], this engine's styles from before them (same sheets and environment). Elements the
     * changes can't reach keep their style objects without selector matching: those outside every changed element's subtree (and,
     * when sheets look at siblings, its later siblings' subtrees, or all its parent's children's) whose parent kept its style. A
     * restyled element whose result equals its old one keeps the old object, so its unchanged descendants are kept too.
     * `:has()`: the last pass's answers are kept and those a change may alter asked again (an ancestor whose answer changed is
     * restyled with its subtree). Null when that would walk too much: the caller restyles everything. [restyled] counts matched elements.
     */
    fun restyle(doc: Document, old: Map<Element, ComputedStyle>, changes: Document.StyleChanges): MutableMap<Element, ComputedStyle>? {
        val subtree = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Element, Boolean>())
        val self = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Element, Boolean>())
        fun allChildren(p: Node) { for (c in p.children) if (c is Element) subtree.add(c) }
        fun following(n: Node) { val p = n.parent ?: return; var after = false; for (c in p.children) { if (c === n) after = true else if (after && c is Element) subtree.add(c) } }
        fun prevElement(p: Node, i: Int): Element? { for (k in minOf(i, p.children.size) - 1 downTo 0) { val x = p.children[k]; if (x is Element) return x }; return null }
        fun nextElement(p: Node, i: Int): Element? { for (k in i until p.children.size) { val x = p.children[k]; if (x is Element) return x }; return null }
        /** Children of [p] before index [before] and from index [from] on are its old neighbours of a child added or removed there. */
        fun around(p: Node, before: Int, from: Int) {
            if (p is Element) self.add(p)
            if (nthLastSensitive) { allChildren(p); return }
            if (siblingSensitive) for (k in from until p.children.size) { val x = p.children[k]; if (x is Element) subtree.add(x) }
            if (lastSensitive) { prevElement(p, before)?.let { subtree.add(it) }; nextElement(p, from)?.let { subtree.add(it) } }   // :last-child, :only-child
        }
        for (e in changes.attrs) { subtree.add(e); if (siblingSensitive) following(e) }
        for (c in changes.inserted) {
            val p = c.parent ?: continue
            if (c !is Element) { allChildren(p); continue }   // a fragment or the like: everything there
            subtree.add(c)
            val i = p.children.indexOf(c)
            around(p, i, i + 1)
        }
        for ((k, p) in changes.removed.withIndex()) { val i = minOf(changes.removedAt[k], p.children.size); around(p, i, i) }
        for (p in changes.textChanged) if (p is Element) self.add(p)
        val memo = hasMemo ?: HasMemo()
        val base = ctx
        if (hasInSubject || hasInAncestor) {
            // `:has()` answers of the last pass are kept; those a change may alter are taken out: every element in a changed element's
            // subtree, and its ancestors, which are asked again: an ancestor whose answer changed is restyled with its subtree
            var walked = 0
            for (e in changes.attrs) for (d in sequenceOf(e) + e.descendants()) { memo.forget(d); if (++walked > MAX_HAS_WALK) return null }
            val ancestors = java.util.LinkedHashSet<Element>()
            fun up(n: Node?) { var a = n; while (a is Element) { ancestors.add(a); a = a.parent } }
            for (e in changes.attrs) up(e.parent); for (c in changes.inserted) up(c.parent); for (p in changes.removed) up(p); for (p in changes.textChanged) up(p)
            val before = ancestors.map { it to memo.forget(it) }
            val c = MatchContext(base.hover, base.active, base.focus, memo)
            for ((a, answers) in before) for ((sel, was) in answers) if (memo.descendantMatches(sel, a, c) != was) { subtree.add(a); if (siblingSensitive || lastSensitive) a.parent?.let { allChildren(it) }; break }
        }
        hasMemo = memo
        val map = java.util.IdentityHashMap<Element, ComputedStyle>()
        val f = AncestorFilter()
        ctx = MatchContext(base.hover, base.active, base.focus, memo, f)
        restyled = 0
        fun walk(e: Element, parent: ComputedStyle?, parentKept: Boolean, dirty: Boolean) {
            val d = dirty || e in subtree
            val o = old[e]
            val cs: ComputedStyle; val kept: Boolean
            if (!d && parentKept && o != null && e !in self) { cs = o; kept = true }
            else {
                f.top = e
                pseudoMemo.remove(e)
                val n = computeStyle(e, parent, null) ?: return
                restyled++
                if (o != null && parentKept && n.raw == o.raw && n.customProps == o.customProps) { cs = o; kept = true } else { cs = n; kept = false }
            }
            map[e] = cs
            if (cs.display == "none") return
            f.push(e)
            for ((i, c) in e.children.withIndex()) { c.indexHint = i; if (c is Element) walk(c, cs, kept, d) }
            f.pop()
        }
        try { doc.documentElement?.let { walk(it, null, true, false) } } finally { ctx = base }
        return map
    }
    /** The last pass's `:has()` answers, for [restyle]. */
    private var hasMemo: HasMemo? = null
    /** Elements [restyle] matched selectors for (the rest kept their styles). */
    var restyled = 0; private set

    private fun computeTreeInto(doc: Document, map: MutableMap<Element, ComputedStyle>, f: AncestorFilter) {
        fun walk(e: Element, parent: ComputedStyle?) {
            f.top = e
            val cs = compute(e, parent) ?: return
            map[e] = cs
            if (cs.display == "none") return
            f.push(e)
            for ((i, c) in e.children.withIndex()) { c.indexHint = i; if (c is Element) walk(c, cs) }
            f.pop()
        }
        doc.documentElement?.let { walk(it, null) }
        f.top = null
    }

    companion object {
        private const val MAX_HAS_WALK = 20000
        private const val MAX_SHARED = 50000
        /** A shared "no style" answer (a pseudo-element without content). */
        private val NO_STYLE = ComputedStyle()
        private val INHERIT_RAW = listOf("fill", "stroke", "stroke-width", "stroke-linecap", "stroke-linejoin", "stroke-opacity", "fill-opacity", "fill-rule", "stroke-dasharray", "stroke-dashoffset", "stroke-miterlimit", "clip-rule", "text-anchor", "dominant-baseline", "paint-order", "shape-rendering", "font-kerning", "text-rendering")
        val KNOWN_PROPS = setOf("display", "position", "float", "clear", "visibility", "overflow", "width", "height", "min-width", "min-height", "max-width", "max-height", "margin", "padding", "border", "border-radius", "top", "right", "bottom", "left", "z-index",
            "color", "background", "background-color", "background-image", "font", "font-family", "font-size", "font-weight", "font-style", "line-height", "text-align", "text-decoration", "text-transform", "white-space", "opacity", "box-shadow", "transform",
            "transition", "animation", "flex", "flex-direction", "flex-wrap", "justify-content", "align-items", "align-self", "align-content", "gap", "grid", "grid-template-columns", "grid-template-rows", "grid-template-areas", "grid-area", "grid-column", "grid-row", "order",
            "aspect-ratio", "object-fit", "box-sizing", "content", "cursor", "pointer-events", "user-select", "letter-spacing", "word-spacing", "text-overflow", "overflow-wrap", "word-break", "vertical-align", "list-style", "outline", "filter", "backdrop-filter", "clip-path", "mix-blend-mode",
            "inset", "column-count", "columns", "table-layout", "border-collapse", "border-spacing", "resize", "appearance", "scroll-behavior", "accent-color", "caret-color", "color-scheme", "will-change", "contain", "isolation", "translate", "rotate", "scale", "place-items", "place-content", "place-self", "row-gap", "column-gap", "text-wrap", "text-indent", "tab-size", "quotes", "counter-reset", "counter-increment", "-webkit-line-clamp", "line-clamp", "-webkit-appearance", "-webkit-text-fill-color", "-webkit-box-orient", "writing-mode")
    }
}
