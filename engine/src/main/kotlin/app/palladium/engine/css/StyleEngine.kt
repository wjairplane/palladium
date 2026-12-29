package app.palladium.engine.css

import app.palladium.engine.dom.*

object MediaEval {
    private val MEDIA_TYPE = Regex("^([a-z-]+)\\s*")
    private val MEDIA_RANGE = Regex("^(?:(.+?)\\s*(<=|>=|<|>|=)\\s*)?(width|height|aspect-ratio|resolution|device-width|device-height|device-aspect-ratio|color|monochrome|color-index)\\s*(?:(<=|>=|<|>|=)\\s*(.+))?$")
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
        val m = MEDIA_TYPE.find(rest)
        if (m != null && m.groupValues[1] !in SET_STYLEENGINE_1) {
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
        val range = if (c.indexOf('<') < 0 && c.indexOf('>') < 0 && c.indexOf('=') < 0) null else MEDIA_RANGE.find(c)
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
    private fun parseFor(f: String, s: String, env: Env) = when (f) { "resolution" -> resNum(s); "color", "monochrome", "color-index" -> s.trim().toDoubleFast() ?: 0.0; else -> parseNum(s, env) }
    private fun ratio(s: String): Double { val p = s.split('/'); return p[0].trim().toDouble() / (p.getOrNull(1)?.trim()?.toDouble() ?: 1.0) }
    private fun resNum(s: String): Double { val t = s.trim().lowercase(); return when { t.endsWith("dppx") -> t.dropLast(4).toDouble(); t.endsWith("x") -> t.dropLast(1).toDouble(); t.endsWith("dpi") -> t.dropLast(3).toDouble() / 96; else -> t.toDoubleFast() ?: 1.0 } }
    private fun parseNum(s: String, env: Env): Double {
        val t = s.trim()
        if (t.contains('/')) return ratio(t)
        return LenParser.parse(t, UnitCtx(16.0, 16.0, env.vw, env.vh), true)?.resolve(0.0) ?: t.toDoubleFast() ?: 0.0
    }
}

// Primitive keys avoid boxing specificity and rule order on every sort comparison.
private class Match(val decl: Declaration, origin: Int, val spec: Int, val order: Int, important: Boolean, val level: Int) : Comparable<Match> {
    private val priority = (if (origin == 0) 0 else 2) + (if (important) 1 else 0)

    override fun compareTo(other: Match): Int {
        if (priority != other.priority) return priority.compareTo(other.priority)
        if (level != other.level) return level.compareTo(other.level)
        if (spec != other.spec) return spec.compareTo(other.spec)
        return order.compareTo(other.order)
    }
}

/**
 * [scope]: the shadow root whose sheet the rule is from (null: the document's, or the UA's). [level]: for the cascade between contexts: a
 * normal declaration from the outer context (the document's rules on a host, `::part()` rules) beats an inner one (`:host`, `::slotted()`),
 * an important one loses to it; rules of one context all have the same level, so it only matters where both apply to one element.
 */
private class Indexed(val sel: Selector, val rule: StyleRule, val origin: Int, val seq: Int, val scope: ShadowRoot? = null, val level: Int = 1) {
    /** Filed under several keys (a subject `:is(.a, #b, p)`): an element with two of them finds it twice, so [StyleEngine.collectFrom] checks before adding. */
    @JvmField var multi = false
    var matches: Array<Match>? = null
}

/** A stylesheet that belongs to a shadow tree (a `<style>`, a stylesheet `<link>` or an adopted sheet in it): its rules apply there only. */
class ScopedSheet(val root: ShadowRoot, val sheet: Stylesheet, val media: String)

class StyleEngine(var env: Env) {
    /** Rules by the key of their last compound; those for pseudo-elements apart, so an element's own pass never scans them and its `::before`/`::after` passes scan only them. */
    private class Index {
        val byId = HashMap<String, ArrayList<Indexed>>(); val byClass = HashMap<String, ArrayList<Indexed>>(); val byTag = HashMap<String, ArrayList<Indexed>>(); val universal = ArrayList<Indexed>(); var size = 0
        /** Rules with `:host` as their subject, `::slotted()` and `::part()`: tried only where a shadow tree makes them possible. */
        val host = ArrayList<Indexed>(); val slotted = ArrayList<Indexed>(); val parts = ArrayList<Indexed>()
    }
    private val main = Index(); private val pseudos = Index()
    /** Rules of shadow roots' sheets by root: ([main]-like, pseudo-element) indexes. A root's rules only match inside its tree (and its host, slotted nodes and parts). */
    private val scoped = java.util.IdentityHashMap<ShadowRoot, Pair<Index, Index>>()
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
        if (media.isNotBlank() && !media(media)) return
        addRules(sheet.rules, origin)
    }

    /** The rules of a stylesheet in [root]'s shadow tree (a `<style>`, a `<link>`, an adopted sheet). */
    fun addScoped(root: ShadowRoot, sheet: Stylesheet, media: String = "") {
        if (media.isNotBlank() && !media(media)) return
        addRules(sheet.rules, 1, root)
    }

    private fun addRules(rules: List<Rule>, origin: Int, scope: ShadowRoot? = null) {
        for (r in rules) when (r) {
            is StyleRule -> for (s in r.selectors) index(Indexed(s, r, origin, seq++, scope, if (scope == null || s.isPartRule) 1 else 0))
            is MediaRule -> if (media(r.query)) addRules(r.rules, origin, scope)
            is SupportsRule -> if (supports(r.cond)) addRules(r.rules, origin, scope)
            is LayerRule -> addRules(r.rules, origin, scope)
            is FontFaceRule -> fontFaces.add(r)
            is KeyframesRule -> keyframes[r.name] = r
            is ImportRule -> imports.add(r)
        }
    }

    /** Media queries answered once each per engine (its environment doesn't change): a page has hundreds of `@media` rules and few distinct queries. */
    private val mediaMemo = HashMap<String, Boolean>()
    private fun media(q: String) = mediaMemo.getOrPut(q) { MediaEval.matches(q, env) }

    fun pendingImports(): List<ImportRule> = imports.toList().also { imports.clear() }

    private fun supports(c: String): Boolean = supportsCondition(c)

    /** What the indexed selectors look at besides an element and its ancestors, for [restyle]: siblings before it, siblings after it, descendants. */
    var siblingSensitive = false; private set
    var lastSensitive = false; private set
    var nthLastSensitive = false; private set
    /** `:has()` in the compound an element is matched as (its style then depends on its descendants), or in one for its ancestors or siblings. */
    var hasInSubject = false; private set
    var hasInAncestor = false; private set
    /** Some `:has()` argument has more than one compound. */
    private var hasComplexArgument = false
    /**
     * Invalidation sets, as browsers keep them, for [restyle]. For each token ("c:" class, "i:" id, "a:" attribute name, including the
     * attributes pseudo-classes such as `:disabled` or `:link` read) that some selector tests on an ancestor of the element it styles:
     * the keys of those selectors' subjects ("c:", "i:", "t:" type, "*" anything). Changing such a token on an element restyles its
     * descendants with one of those keys (all of them for "*"); any other attribute change restyles only the element itself, its
     * descendants following only if its style changed. [siblingTokens]: tokens tested on an earlier sibling (`.a + .b`).
     */
    private val tokenSubjects = HashMap<String, HashSet<String>>()
    private val siblingTokens = HashSet<String>()
    /** Subjects of selectors that look at siblings for an ancestor's sake (`li:first-child a`, `.a + .b .c`): restyled under a sibling whose position changed. */
    private val siblingSubjects = HashSet<String>()
    private fun noteSelector(x: Selector, subject: Boolean = true, sibling: Boolean = false, key: String = subjectKey(x)) {
        for ((i, c) in x.compounds.withIndex()) {
            val last = i == x.compounds.size - 1
            val isSubject = subject && last
            val leftOfSibling = !last && x.compounds[i + 1].comb.let { it == Comb.NEXT || it == Comb.SUBSEQUENT }
            val sib = sibling || leftOfSibling
            if (c.comb == Comb.NEXT || c.comb == Comb.SUBSEQUENT) { siblingSensitive = true; if (!isSubject) siblingSubjects.add(key) }
            fun token(t: String) { if (!isSubject) tokenSubjects.getOrPut(t) { HashSet() }.add(key); if (sib) siblingTokens.add(t) }
            for (p in c.parts) {
                when (p) { is Simple.Class -> token("c:" + p.cls); is Simple.Id -> token("i:" + p.id); is Simple.Attr -> token("a:" + p.name.lowercase()); else -> {} }
                if (p !is Simple.Pseudo) continue
                when (p.name) {
                    "first-child", "nth-child", "first-of-type", "nth-of-type" -> { siblingSensitive = true; if (!isSubject) siblingSubjects.add(key) }
                    "last-child", "only-child", "last-of-type", "only-of-type" -> { lastSensitive = true; if (!isSubject) siblingSubjects.add(key) }
                    "nth-last-child", "nth-last-of-type" -> { nthLastSensitive = true; if (!isSubject) siblingSubjects.add(key) }
                    "has" -> { if (isSubject) hasInSubject = true else hasInAncestor = true; if (p.inner?.any { it.compounds.size > 1 } != false) hasComplexArgument = true }
                    in ATTR_PSEUDOS -> for (a in ATTR_PSEUDOS[p.name]!!) token("a:$a")
                }
                if (p.name != "has") p.inner?.forEach { noteSelector(it, isSubject, sib, key) }
            }
        }
    }
    private fun subjectKey(x: Selector): String {
        val parts = x.compounds.last().parts
        parts.firstNotNullOfOrNull { it as? Simple.Id }?.let { return "i:" + it.id }
        parts.firstNotNullOfOrNull { it as? Simple.Class }?.let { return "c:" + it.cls }
        parts.firstNotNullOfOrNull { it as? Simple.Type }?.let { return "t:" + it.lower }
        return "*"
    }
    /** Whether [e] has one of [keys] (see [tokenSubjects]). */
    private fun hasKey(e: Element, keys: Set<String>): Boolean {
        if ("t:" + e.localName in keys || e.namespace != Element.HTML_NS && "t:" + e.localName.lowercase() in keys) return true
        if (e.id.isNotEmpty() && "i:" + e.id in keys) return true
        for (c in e.classList) if ("c:$c" in keys) return true
        return false
    }
    /** The subject keys whose style the attribute change [k] of [changes] can alter below the element (null: none), and whether it can alter later siblings. */
    private fun attrReach(changes: Document.StyleChanges, k: Int): Pair<Set<String>?, Boolean> {
        val e = changes.attrs[k]; val name = changes.attrNames[k]; val old = changes.attrOld[k]
        if (name.isEmpty()) return ALL to true   // a control's state: `:checked` and the like, wherever they are
        val toks = ArrayList<String>(4); toks.add("a:$name")
        if (name == "class") { val now = e.classList; val before = old?.let { splitClasses(it) } ?: emptyList(); for (c in now) if (c !in before) toks.add("c:$c"); for (c in before) if (c !in now) toks.add("c:$c") }
        if (name == "id") { if (old != null) toks.add("i:$old"); toks.add("i:" + e.id) }
        var keys: HashSet<String>? = null
        for (t in toks) tokenSubjects[t]?.let { (keys ?: HashSet<String>().also { keys = it }).addAll(it) }
        return keys to toks.any { it in siblingTokens }
    }

    private fun index(ix: Indexed) {
        val sc = ix.scope
        // `:host` and `::slotted()` mean nothing in the document's own sheets
        if (sc == null && (ix.sel.isHostRule || ix.sel.isSlottedRule)) return
        noteSelector(ix.sel)
        val pair = if (sc == null) null else scoped.getOrPut(sc) { Index() to Index() }
        val pe = ix.sel.pseudoElement != null
        put(if (pair != null) (if (pe) pair.second else pair.first) else if (pe) pseudos else main, ix)
    }
    private fun put(t: Index, ix: Indexed) {
        t.size++
        if (ix.sel.isPartRule) { t.parts.add(ix); return }
        if (ix.sel.isSlottedRule) { t.slotted.add(ix); return }
        if (ix.sel.isHostRule && ix.sel.compounds.last().parts.any { it is Simple.Pseudo && (it.name == "host" || it.name == "host-context") }) { t.host.add(ix); return }
        val byId = t.byId; val byClass = t.byClass; val byTag = t.byTag; val universal = t.universal
        val last = ix.sel.compounds.last().parts
        val id = last.filterIsInstance<Simple.Id>().firstOrNull()
        if (id != null) { byId.getOrPut(id.id) { ArrayList() }.add(ix); return }
        val cls = last.filterIsInstance<Simple.Class>().firstOrNull()
        if (cls != null) { byClass.getOrPut(cls.cls) { ArrayList() }.add(ix); return }
        val tag = last.filterIsInstance<Simple.Type>().firstOrNull()
        if (tag != null) { byTag.getOrPut(tag.name.lowercase()) { ArrayList() }.add(ix); return }
        // a subject that is only `:is(...)`/`:where(...)` (NYT: 70% of all selector tests were these, tried against every element): file it under the
        // keys of the alternatives, if each of them has one
        val any = last.firstOrNull { it is Simple.Pseudo && (it.name == "is" || it.name == "where" || it.name == "matches") && !it.inner.isNullOrEmpty() } as Simple.Pseudo?
        if (any != null) {
            val keys = LinkedHashSet<String>()
            for (alt in any.inner!!) {
                val ps = alt.compounds.last().parts
                val k = ps.firstNotNullOfOrNull { it as? Simple.Id }?.let { "i:" + it.id } ?: ps.firstNotNullOfOrNull { it as? Simple.Class }?.let { "c:" + it.cls }
                    ?: ps.firstNotNullOfOrNull { it as? Simple.Type }?.let { "t:" + it.name.lowercase() }
                if (k == null) { keys.clear(); break }
                keys.add(k)
            }
            if (keys.isNotEmpty()) {
                ix.multi = keys.size > 1
                for (k in keys) when (k[0]) { 'i' -> byId.getOrPut(k.substring(2)) { ArrayList() }.add(ix); 'c' -> byClass.getOrPut(k.substring(2)) { ArrayList() }.add(ix); else -> byTag.getOrPut(k.substring(2)) { ArrayList() }.add(ix) }
                return
            }
        }
        universal.add(ix)
    }

    /** The shadow root [e] is in, or null for the document's tree (and detached trees). */
    private fun scopeOf(e: Element): ShadowRoot? { var x: Node = e; while (true) x = x.parent ?: return x as? ShadowRoot }

    /** The rules whose selectors match [e] (as [pseudo]), into [out]: what its style is built from, besides hints and inline style. */
    private fun collectRules(e: Element, pseudo: String?, out: ArrayList<Indexed>) {
        val d = e.document
        if (d != null && d.shadowCount > 0) { collectScoped(e, pseudo, out, d); return }
        val t = if (pseudo == null) main else pseudos
        if (t.size == 0) return
        collectFrom(t, e, pseudo, out, ctx)
    }
    private fun collectFrom(t: Index, e: Element, pseudo: String?, out: ArrayList<Indexed>, c: MatchContext, uaOnly: Boolean = false) {
        if (t.size == 0) return
        fun consider(list: List<Indexed>?) {
            if (list == null) return
            for (ix in list) if ((!uaOnly || ix.origin == 0) && ix.sel.pseudoElement == pseudo && ix.sel.matches(e, c) && !(ix.multi && out.any { it === ix })) out.add(ix)
        }
        if (e.id.isNotEmpty()) consider(t.byId[e.id])
        for (cl in e.classList) consider(t.byClass[cl])
        consider(t.byTag[e.localName]); if (e.namespace != Element.HTML_NS) consider(t.byTag[e.localName.lowercase()])
        consider(t.universal)
    }
    private fun collectList(list: List<Indexed>, e: Element, pseudo: String?, out: ArrayList<Indexed>, c: MatchContext) {
        for (ix in list) if (ix.sel.pseudoElement == pseudo && ix.sel.matches(e, c)) out.add(ix)
    }
    /**
     * [collectRules] on a page with shadow DOM: an element is matched by the rules of its own tree only (the document's, or its shadow root's);
     * besides, a host by `:host` rules of its own root, a node a host's slot takes by that root's `::slotted()` rules, and a part by the `::part()`
     * rules of the tree its host is in.
     */
    private fun collectScoped(e: Element, pseudo: String?, out: ArrayList<Indexed>, d: Document) {
        val scope = scopeOf(e)
        if (scope == null) collectFrom(if (pseudo == null) main else pseudos, e, pseudo, out, ctx)
        else {
            // the user agent's rules apply everywhere; the document's author rules don't reach into a shadow tree
            collectFrom(if (pseudo == null) main else pseudos, e, pseudo, out, ctx, uaOnly = true)
            scoped[scope]?.let { collectFrom(if (pseudo == null) it.first else it.second, e, pseudo, out, ctx.scoped(scope)) }
        }
        e.shadow?.let { sr -> scoped[sr]?.let { collectList((if (pseudo == null) it.first else it.second).host, e, pseudo, out, ctx.scoped(sr)) } }
        val p = e.parent
        if (p is Element) p.shadow?.let { sr -> scoped[sr]?.let { collectList((if (pseudo == null) it.first else it.second).slotted, e, pseudo, out, ctx.scoped(sr)) } }
        if (scope != null) {
            val hostScope = scopeOf(scope.host)
            val t = if (hostScope == null) (if (pseudo == null) main else pseudos) else scoped[hostScope]?.let { if (pseudo == null) it.first else it.second }
            if (t != null) collectList(t.parts, e, pseudo, out, ctx.scoped(hostScope))
        }
    }

    // A selector's cascade keys are immutable. Keep only the matches, never element-specific
    // values or resolved variables. Bound the cache even for large comma-separated selectors.
    private var remainingMatches = 4096
    private fun matchesOf(rules: List<Indexed>, hints: List<Declaration>, inlineStyle: List<Declaration>?): ArrayList<Match> {
        var size = hints.size + (inlineStyle?.size ?: 0)
        for (i in rules.indices) size += rules[i].rule.decls.size
        val out = ArrayList<Match>(size)
        for (i in rules.indices) {
            val ix = rules[i]
            val decls = ix.rule.decls
            val cached = ix.matches
            if (cached != null) {
                for (m in cached) out.add(m)
                continue
            }
            // Important declarations reverse the order of the shadow contexts.
            for (d in decls) out.add(Match(d, ix.origin, ix.sel.specificity, ix.seq, d.important, if (d.important) 1 - ix.level else ix.level))
            if (decls.isNotEmpty() && decls.size <= remainingMatches) {
                remainingMatches -= decls.size
                ix.matches = Array(decls.size) { out[out.size - decls.size + it] }
            }
        }
        for (d in hints) out.add(Match(d, 1, -1, -1, false, 0))
        inlineStyle?.forEach { out.add(Match(it, 1, Int.MAX_VALUE, Int.MAX_VALUE, it.important, 2)) }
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
        val r = buildStyle(parent, pseudo, matchesOf(rules, hints, inline))
        if (key != null) { if (shared.size > MAX_SHARED) shared.clear(); shared[key] = r ?: NO_STYLE }
        return r
    }

    private fun buildStyle(parent: ComputedStyle?, pseudo: String?, sorted: ArrayList<Match>): ComputedStyle? {
        if (pseudo != null && sorted.isEmpty()) return null
        sorted.sort() // stable for declarations in the same rule
        // the parent's custom properties are shared unless this element declares its own (copying them per element was a hot spot)
        var custom: Map<String, String> = parent?.customProps ?: emptyMap()
        if (sorted.any { it.decl.prop.startsWith("--") }) {
            // only what differs from the inherited value is kept (a design system declares its hundreds of tokens on many elements, mostly with the values they inherit anyway)
            val own = HashMap<String, String>(); for (x in sorted) if (x.decl.prop.startsWith("--")) own[x.decl.prop] = x.decl.value
            own.entries.removeIf { custom[it.key] == it.value || it.value.trim().lowercase().let { v -> v == "inherit" || v == "unset" } }   // `--x: inherit` and `unset` keep the inherited value
            if (own.isNotEmpty()) custom = CustomProps.extend(custom, own)
        }
        val longs = LinkedHashMap<String, String>()
        // light-dark(a, b) takes a or b by the element's own color-scheme (its declaration, else the inherited one)
        var darkScheme: Boolean? = null
        for (m in sorted) {
            val p = m.decl.prop
            if (p.startsWith("--")) continue
            var v = m.decl.value
            if (v.contains("var(")) v = substituteVars(v, custom, 0) ?: continue
            if (v.contains("light-dark(")) {
                if (darkScheme == null) {
                    var cscheme = parent?.colorScheme ?: "normal"
                    for (x in sorted) if (x.decl.prop == "color-scheme") cscheme = x.decl.value.let { if (it.contains("var(")) substituteVars(it, custom, 0) ?: cscheme else it }.trim().lowercase()
                    darkScheme = usesDark(cscheme, env.darkMode)
                }
                v = resolveLightDark(v, darkScheme == true)
            }
            if (pseudo != null || true) Shorthands.expand(p, v, longs)
        }
        // keywords
        val parentRaw = parent?.raw ?: emptyMap()
        // The expansion map is private to this element. Resolve keywords in place so
        // we do not allocate a second table and a second entry for every longhand.
        val resolved = longs
        val entries = resolved.entries.iterator()
        while (entries.hasNext()) {
            val entry = entries.next()
            when (entry.value.trim().lowercase()) {
                "inherit" -> {
                    val value = parentRaw[entry.key]
                    if (value != null) entry.setValue(value) else entries.remove()
                }
                "initial", "revert", "revert-layer", "unset" -> entries.remove()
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
            var rep = custom[name]?.takeUnless { it.trim().equals("initial", true) }   // `--x: initial` is the guaranteed-invalid value: var() takes its fallback
            if (rep != null && rep.contains("var(")) rep = substituteVars(rep, custom, depth + 1)
            if (rep == null) { rep = fallback?.let { if (it.contains("var(")) substituteVars(it, custom, depth + 1) else it } ?: return null }
            s = s.substring(0, i) + rep.trim() + s.substring(j + 1)
        }
    }
    /** The used scheme for a `color-scheme` value: `dark` alone is dark, `light dark` follows the user's preference, anything else is light. */
    private fun usesDark(scheme: String, preferDark: Boolean): Boolean {
        val w = scheme.split(' ').filter { it.isNotEmpty() && it != "only" }
        val l = "light" in w; val d = "dark" in w
        return if (d && l) preferDark else d
    }
    /** Replaces every `light-dark(a, b)` in [v] by `a` or `b` (nested ones included). Left as it is when malformed. */
    private fun resolveLightDark(v: String, dark: Boolean): String {
        var s = v; var guard = 0
        while (guard++ < 32) {
            var i = s.indexOf("light-dark(")
            while (i > 0 && (s[i - 1].isLetterOrDigit() || s[i - 1] == '-')) i = s.indexOf("light-dark(", i + 1)
            if (i < 0) return s
            var d = 0; var j = i + 10
            while (j < s.length) { if (s[j] == '(') d++ else if (s[j] == ')') { d--; if (d == 0) break }; j++ }
            if (j >= s.length) return s
            val inner = s.substring(i + 11, j); val c = topComma(inner)
            if (c < 0) return s
            s = s.substring(0, i) + (if (dark) inner.substring(c + 1) else inner.substring(0, c)).trim() + s.substring(j + 1)
        }
        return s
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
    fun restyle(doc: Document, old: Map<Element, ComputedStyle>, changes: Document.StyleChanges, newRules: ((Element) -> Boolean)? = null): MutableMap<Element, ComputedStyle>? {
        val subtree = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Element, Boolean>())
        val self = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Element, Boolean>())
        fun allChildren(p: Node) { for (c in p.children) if (c is Element) subtree.add(c) }
        fun following(n: Node) { val p = n.parent ?: return; var after = false; for (c in p.children) { if (c === n) after = true else if (after && c is Element) subtree.add(c) } }
        fun prevElement(p: Node, i: Int): Element? { for (k in minOf(i, p.children.size) - 1 downTo 0) { val x = p.children[k]; if (x is Element) return x }; return null }
        fun nextElement(p: Node, i: Int): Element? { for (k in i until p.children.size) { val x = p.children[k]; if (x is Element) return x }; return null }
        /** Children of [p] before index [before] and from index [from] on are its old neighbours of a child added or removed there. */
        /** Restyle [x]'s descendants that have one of [keys] (all of them for "*"). */
        fun below(x: Element, keys: Set<String>) {
            if ("*" in keys) { subtree.add(x); return }
            for (d in (if (doc.shadowCount > 0) x.deepDescendants() else x.descendants())) if (hasKey(d, keys)) self.add(d)   // `:host(.a) b` reaches into the host's shadow tree
        }
        /**
         * Shadow DOM: a change that can move nodes between slots or change what a slot shows (a slot attribute, a slot's name, nodes inserted or removed
         * under a host or in a shadow tree) changes the flat tree below the host: the host's whole flat subtree is styled again.
         */
        fun hostOf(n: Node?): Element? {
            if (n == null) return null
            if (n is Element && n.shadow != null) return n
            val root = n.treeRoot()
            return (root as? ShadowRoot)?.host
        }
        fun flatChange(n: Node?) { if (doc.shadowCount > 0) hostOf(n)?.let { subtree.add(it) } }
        // neighbours whose own match may change, and below them what looks at siblings for an ancestor's sake
        fun mark(x: Element) { self.add(x); if (siblingSubjects.isNotEmpty()) below(x, siblingSubjects) }
        fun around(p: Node, before: Int, from: Int) {
            if (p is Element) self.add(p)
            if (nthLastSensitive) { for (c in p.children) if (c is Element) mark(c); return }
            if (siblingSensitive) for (k in from until p.children.size) { val x = p.children[k]; if (x is Element) mark(x) }
            if (lastSensitive) { prevElement(p, before)?.let { mark(it) }; nextElement(p, from)?.let { mark(it) } }   // :last-child, :only-child
        }
        for ((k, e) in changes.attrs.withIndex()) {
            if (doc.shadowCount > 0 && (changes.attrNames[k] == "slot" || changes.attrNames[k] == "name")) { flatChange(e.parent); flatChange(e) }
            val (keys, sib) = attrReach(changes, k)
            self.add(e); if (keys != null) below(e, keys)
            if (sib && siblingSensitive) following(e)
        }
        for (c in changes.inserted) {
            val p = c.parent ?: continue
            flatChange(p)
            if (c !is Element) { allChildren(p); continue }   // a fragment or the like: everything there
            subtree.add(c)
            val i = c.indexIn(p)
            around(p, i, i + 1)
        }
        for ((k, p) in changes.removed.withIndex()) { flatChange(p); val i = minOf(changes.removedAt[k], p.children.size); around(p, i, i) }
        for (p in changes.textChanged) if (p is Element) self.add(p)
        // sheets added since [old] (see [adopting]): the elements their rules match
        if (newRules != null) doc.documentElement?.let { r -> self.add(r); for (d in r.descendants()) if (newRules(d)) self.add(d) }
        val memo = hasMemo ?: HasMemo()
        val base = ctx
        if (hasInSubject || hasInAncestor) {
            // `:has()` answers of the last pass are kept; those a change may alter are taken out: every element in a changed element's
            // subtree, and its ancestors, which are asked again: an ancestor whose answer changed is restyled with its subtree
            var walked = 0
            // with combinators in an argument (`:has(.a .b)`), whether a descendant matches can depend on a changed element above it
            if (hasComplexArgument) for (e in changes.attrs) for (d in sequenceOf(e) + e.descendants()) { memo.forget(d); if (++walked > MAX_HAS_WALK) return null }
            else for (e in changes.attrs) memo.forget(e)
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
                if (o != null && parentKept && (n === o || n.raw == o.raw) && n.customProps == o.customProps) { cs = o; kept = true } else { cs = n; kept = false }
            }
            map[e] = cs
            if (cs.display == "none") return
            f.push(e)
            for ((i, c) in e.flatChildren().withIndex()) { c.indexHint = i; if (c is Element) walk(c, cs, kept, d) }
            f.pop()
        }
        try { doc.documentElement?.let { walk(it, null, true, false) } } finally { ctx = base }
        return map
    }
    /** The last pass's `:has()` answers, for [restyle]. */
    private var hasMemo: HasMemo? = null

    /**
     * For a pass after stylesheets were added to the list: this engine has all of them; [prev] styled the document with the others.
     * Takes over its `:has()` answers (they depend on the DOM, not on the sheets) and returns a test for [restyle]'s newRules: whether
     * a rule of the [added] sheets matches an element (only those are matched again; pseudo-element rules are left out, since this
     * engine computes every pseudo-element style anew).
     */
    fun adopting(prev: StyleEngine, added: List<Pair<Stylesheet, String>>): (Element) -> Boolean {
        hasMemo = prev.hasMemo
        val ix = Index()
        fun rules(l: List<Rule>) { for (r in l) when (r) {
            is StyleRule -> for (x in r.selectors) if (x.pseudoElement == null) put(ix, Indexed(x, r, 1, 0))
            is MediaRule -> if (media(r.query)) rules(r.rules)
            is SupportsRule -> if (supports(r.cond)) rules(r.rules)
            is LayerRule -> rules(r.rules)
            else -> {}
        } }
        for ((sh, media) in added) if (media.isBlank() || media(media)) rules(sh.rules)
        val plain = MatchContext(ctx.hover, ctx.active, ctx.focus)
        return { e ->
            fun any(l: List<Indexed>?) = l != null && l.any { it.sel.matches(e, plain) }
            (e.id.isNotEmpty() && any(ix.byId[e.id])) || e.classList.any { any(ix.byClass[it]) } || any(ix.byTag[e.localName]) || any(ix.universal)
        }
    }
    /** Elements [restyle] matched selectors for (the rest kept their styles). */
    var restyled = 0; private set

    private fun computeTreeInto(doc: Document, map: MutableMap<Element, ComputedStyle>, f: AncestorFilter) {
        fun walk(e: Element, parent: ComputedStyle?) {
            f.top = e
            val cs = compute(e, parent) ?: return
            map[e] = cs
            if (cs.display == "none") return
            f.push(e)
            for ((i, c) in e.flatChildren().withIndex()) { c.indexHint = i; if (c is Element) walk(c, cs) }
            f.pop()
        }
        doc.documentElement?.let { walk(it, null) }
        f.top = null
    }

    companion object {
        /** `@supports` conditions don't depend on the page: answered once per text for the whole process. */
        fun supportsCondition(c: String): Boolean = SUPPORTS_MEMO[c] ?: supportsNow(c).also { if (SUPPORTS_MEMO.size > 2000) SUPPORTS_MEMO.clear(); SUPPORTS_MEMO[c] = it }
        private fun supportsNow(c: String): Boolean {
            val t = c.trim().lowercase()
            if (t.startsWith("not ")) return !supportsCondition(t.substring(4))
            if (t.startsWith("selector(")) return true
            val parts = SUPPORTS_DECL.findAll(t).toList()
            if (parts.isEmpty()) return false
            val ok = parts.map { m -> val p = m.groupValues[1]; p in KNOWN_PROPS || p.startsWith("--") || Shorthands.isShorthand(p) }
            return if (t.contains(" or ")) ok.any { it } else ok.all { it }
        }


        private val SUPPORTS_MEMO = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
        private val SUPPORTS_DECL = Regex("\\(\\s*([a-z-]+)\\s*:\\s*([^)]*(?:\\([^)]*\\)[^)]*)*)\\)")
        private const val MAX_HAS_WALK = 20000
        private const val MAX_SHARED = 50000
        private val ALL = setOf("*")
        /** Pseudo-classes and the attributes they read (a control's live state is a change of its own: see [attrReach]). */
        private val ATTR_PSEUDOS = mapOf("checked" to listOf("checked", "selected"), "default" to listOf("checked", "selected"), "disabled" to listOf("disabled"), "enabled" to listOf("disabled"),
            "link" to listOf("href"), "any-link" to listOf("href"), "required" to listOf("required"), "optional" to listOf("required"), "read-only" to listOf("readonly", "disabled"),
            "read-write" to listOf("readonly", "disabled"), "placeholder-shown" to listOf("placeholder", "value"))
        /** A shared "no style" answer (a pseudo-element without content). */
        private val NO_STYLE = ComputedStyle()
        private val INHERIT_RAW = listOf("fill", "stroke", "stroke-width", "stroke-linecap", "stroke-linejoin", "stroke-opacity", "fill-opacity", "fill-rule", "stroke-dasharray", "stroke-dashoffset", "stroke-miterlimit", "clip-rule", "text-anchor", "dominant-baseline", "paint-order", "shape-rendering", "font-kerning", "text-rendering")
        val KNOWN_PROPS = setOf("display", "position", "float", "clear", "visibility", "overflow", "width", "height", "min-width", "min-height", "max-width", "max-height", "margin", "padding", "border", "border-radius", "top", "right", "bottom", "left", "z-index",
            "color", "background", "background-color", "background-image", "font", "font-family", "font-size", "font-weight", "font-style", "line-height", "text-align", "text-decoration", "text-transform", "white-space", "opacity", "box-shadow", "transform",
            "transition", "animation", "flex", "flex-direction", "flex-wrap", "justify-content", "align-items", "align-self", "align-content", "gap", "grid", "grid-template-columns", "grid-template-rows", "grid-template-areas", "grid-area", "grid-column", "grid-row", "order",
            "aspect-ratio", "object-fit", "box-sizing", "content", "cursor", "pointer-events", "user-select", "letter-spacing", "word-spacing", "text-overflow", "overflow-wrap", "word-break", "vertical-align", "list-style", "outline", "filter", "backdrop-filter", "clip-path", "clip", "mix-blend-mode", "mask-image", "-webkit-mask-image",
            "inset", "column-count", "columns", "table-layout", "border-collapse", "border-spacing", "resize", "appearance", "scroll-behavior", "accent-color", "caret-color", "color-scheme", "will-change", "contain", "isolation", "translate", "rotate", "scale", "place-items", "place-content", "place-self", "row-gap", "column-gap", "text-wrap", "text-indent", "tab-size", "quotes", "counter-reset", "counter-increment", "-webkit-line-clamp", "line-clamp", "-webkit-appearance", "-webkit-text-fill-color", "-webkit-box-orient", "writing-mode")
    }
}

// sets the hot paths test against, built once
private val SET_STYLEENGINE_1 = setOf("and", "or", "not")


/**
 * An element's custom properties: its own differing declarations over its parent's map, which is shared, not copied. nytimes.com declares about 1500
 * `--x` variables and used to copy the whole inherited map for each element that declared any: 3 million map entries, about 100 MB. Lookups walk at most
 * [MAX_DEPTH] links; past that the chain is flattened into one map. `equals` is conservative (same parent object and equal own declarations, else not
 * equal): it only decides that a restyled element kept its style, where a false "different" costs a restyle at most.
 */
class CustomProps private constructor(private val parent: Map<String, String>, private val own: Map<String, String>, val depth: Int) : AbstractMap<String, String>() {
    private val flat: Map<String, String> by lazy(LazyThreadSafetyMode.PUBLICATION) { HashMap(parent).also { it.putAll(own) } }
    override fun get(key: String): String? = own[key] ?: parent[key]
    override fun containsKey(key: String) = own.containsKey(key) || parent.containsKey(key)
    override val entries: Set<Map.Entry<String, String>> get() = flat.entries
    override val size: Int get() = flat.size
    override fun equals(other: Any?) = other === this || (other is CustomProps && other.parent === parent && own == other.own)
    override fun hashCode() = own.hashCode() * 31 + System.identityHashCode(parent)
    companion object {
        const val MAX_DEPTH = 6
        fun extend(parent: Map<String, String>, own: HashMap<String, String>): Map<String, String> = when {
            parent.isEmpty() -> own
            parent is CustomProps && parent.depth >= MAX_DEPTH -> HashMap(parent.flat).also { it.putAll(own) }
            else -> CustomProps(parent, own, (parent as? CustomProps)?.depth?.plus(1) ?: 1)
        }
    }
}
