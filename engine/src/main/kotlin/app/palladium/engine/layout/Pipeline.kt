package app.palladium.engine.layout

import app.palladium.engine.css.*
import app.palladium.engine.dom.*
import app.palladium.engine.html.Html

class RenderTree(val doc: Document, val styles: Map<Element, ComputedStyle>, val root: BlockBox?, val engine: StyleEngine, val layout: LayoutEngine, val boxes: Map<Element, Box>) {
    /** What painting works out from the (immutable) boxes once per tree, such as a stacking context's sorted layers; the painter owns the entries. */
    val paintCache = java.util.concurrent.ConcurrentHashMap<Any, Any>()
}

object Pipeline {
    /** Collect author stylesheets embedded in the document (<style> and inline); linked sheets must be supplied by [extra]. */
    fun embeddedStyles(doc: Document, engine: StyleEngine) {
        val head = doc.documentElement ?: return
        fun isCss(e: Element) = e.isHtml("style") && (e.getAttribute("type")?.lowercase().let { it == null || it == "" || it == "text/css" })
        for (e in sequenceOf(head) + head.descendants()) {
            if (isCss(e)) {
                val media = e.getAttribute("media") ?: ""
                engine.add(CssParser.parse(e.textContent), 1, media)
            }
        }
        // `<style>`s in shadow trees apply to their own tree only
        if (doc.shadowCount > 0) for (h in head.deepDescendants()) h.shadow?.let { sr ->
            fun go(n: Node) { for (c in n.children) if (c is Element) { if (isCss(c)) engine.addScoped(sr, CssParser.parse(c.textContent), c.getAttribute("media") ?: ""); go(c) } }
            go(sr)
        }
    }

    fun layout(doc: Document, vw: Double, vh: Double, measurer: TextMeasurer, res: Resources = NoResources, env: Env = Env(vw, vh), extraSheets: List<Pair<Stylesheet, String>> = emptyList(), useEmbedded: Boolean = true,
               styleCache: StyleCache? = null, stats: LayoutStats? = null, scoped: List<ScopedSheet> = emptyList()): RenderTree {
        val t0 = System.nanoTime(); val a0 = app.palladium.engine.page.Profiler.threadAllocatedBytes()
        var styledElements = -1   // -1: styles kept whole
        var why = "kept"
        val cache = if (useEmbedded) null else styleCache
        // only a cache's owner takes the document's changes (another layout of it would leave the cache without them)
        val (v, changes) = if (cache != null) doc.takeStyleChanges(cache) else doc.styleVersion to Document.StyleChanges().also { it.all = true }
        val cached = cache?.get(doc, env, extraSheets, scoped)
        var se: StyleEngine? = null; var styles: MutableMap<Element, ComputedStyle>? = null
        try {
            if (cached != null && cached.version == v) { se = cached.engine; styles = cached.styles }
            else if (cached != null && !changes.all) { why = "restyle ${changes.size} changes"; cached.engine.restyle(doc, cached.styles, changes)?.let { se = cached.engine; styles = it; styledElements = cached.engine.restyled } }
            else if (cached == null && !changes.all && scoped.isEmpty()) cache?.earlier(doc, env, extraSheets)?.let { (prev, added) ->
                why = "sheets added (${added.size}), ${changes.size} changes"
                // sheets were added to the ones the last pass used (a script's <style> or <link>): restyle what their rules can reach
                val e = newEngine(doc, env, extraSheets)
                val keys = e.adopting(prev.engine, added)
                e.restyle(doc, prev.styles, changes, keys)?.let { se = e; styles = it; styledElements = e.restyled }
            }
            if (styles == null) {
                why = "full: " + (if (cache == null) "no cache" else if (cached == null && changes.all) "first pass or sheets/env changed (${changes.why.ifEmpty { "taker's first" }})" else if (cached == null) "sheets or environment changed" else if (changes.all) "too many or unknown changes (${changes.why})" else "restyle gave up (:has walk)") + (if (why != "kept") "; was $why" else "")
                val e = newEngine(doc, env, extraSheets, useEmbedded, scoped); se = e
                styles = e.computeTree(doc)
                styledElements = styles.size
            }
            if (styledElements >= 0) { propagateOverflow(doc, styles!!); cache?.put(doc, v, env, extraSheets, se!!, styles, scoped) }
        } catch (e: Throwable) { cache?.clear(); throw e }
        se!!; styles!!
        (measurer as? StyleAware)?.styled(se!!.fontFaces)
        val t1 = System.nanoTime(); val a1 = app.palladium.engine.page.Profiler.threadAllocatedBytes()
        val builder = BoxBuilder(doc, styles, se, res)
        val root = builder.build()
        val t2 = System.nanoTime(); val a2 = app.palladium.engine.page.Profiler.threadAllocatedBytes()
        val le = LayoutEngine(measurer, res, vw, vh)
        if (root != null) le.layout(root)
        stats?.add(styledElements, t1 - t0, t2 - t1, System.nanoTime() - t2, le, why, if (a0 < 0) null else longArrayOf(a1 - a0, a2 - a1, app.palladium.engine.page.Profiler.threadAllocatedBytes() - a2), styles.size)
        return RenderTree(doc, styles, root, se, le, builder.boxOf)
    }

    private fun newEngine(doc: Document, env: Env, extraSheets: List<Pair<Stylesheet, String>>, useEmbedded: Boolean = false, scoped: List<ScopedSheet> = emptyList()): StyleEngine {
        val e = StyleEngine(env)
        if (doc.quirks) e.add(UserAgent.quirksSheet, 0)
        if (useEmbedded) embeddedStyles(doc, e)
        for ((s, m) in extraSheets) e.add(s, 1, m)
        for (x in scoped) e.addScoped(x.root, x.sheet, x.media)
        return e
    }

    /** CSS Overflow 3: body's overflow propagates to the viewport when the root's is visible. */
    fun propagateOverflow(doc: Document, styles: Map<Element, ComputedStyle>) {
        val root = doc.documentElement ?: return
        val rs = styles[root] ?: return
        val body = doc.body?.let { styles[it] }
        // from the declared values, not the computed ones this sets: a later restyle may hand back the same (already changed) root style
        fun visible(p: String) = (rs.raw[p] ?: "visible").lowercase() == "visible"
        if (visible("overflow-x") && visible("overflow-y")) {
            if (body != null) { body.overflowX = "visible"; body.overflowY = "visible" }
        }
        rs.overflowX = "visible"; rs.overflowY = "visible"
    }

    fun layoutHtml(html: String, vw: Double = 800.0, vh: Double = 600.0, measurer: TextMeasurer = FixedMeasurer): RenderTree = layout(Html.parse(html), vw, vh, measurer)
}

/** Deterministic metrics: every glyph is 0.5em wide, ascent 0.8em, descent 0.2em. Used for tests and headless rendering. */
object FixedMeasurer : TextMeasurer {
    override fun width(text: String, font: FontSpec) = text.length * font.size * 0.5
    override fun ascent(font: FontSpec) = font.size * 0.8
    override fun descent(font: FontSpec) = font.size * 0.2
}

/**
 * The last style pass of a page, for the next layout: kept whole while nothing it depends on changed (the document's
 * [Document.styleVersion], the stylesheets, same objects and media, and the environment), so a layout for a new image, a text change
 * or a script's geometry read skips style (two thirds of a full layout of a large page); after DOM changes only what they can reach
 * is restyled ([StyleEngine.restyle]). Each cache takes the document's changes for itself; callers of one cache serialize on the page.
 */
class StyleCache {
    class Entry(val doc: Document, val version: Int, val env: Env, val sheets: List<Pair<Stylesheet, String>>, val engine: StyleEngine, val styles: MutableMap<Element, ComputedStyle>, val scoped: List<ScopedSheet> = emptyList())
    private var entry: Entry? = null
    /** The last pass if it was made for [d] with these sheets and environment (its [Entry.version] says whether [d] changed since). */
    fun get(d: Document, e: Env, sh: List<Pair<Stylesheet, String>>, scoped: List<ScopedSheet> = emptyList()): Entry? {
        val x = entry ?: return null
        return if (x.doc === d && sameEnv(x.env, e) && sameSheets(x.sheets, sh) && sameScoped(x.scoped, scoped)) x else null
    }
    private fun sameScoped(a: List<ScopedSheet>, b: List<ScopedSheet>): Boolean {
        if (a.size != b.size) return false
        for (i in a.indices) if (a[i].root !== b[i].root || a[i].sheet !== b[i].sheet || a[i].media != b[i].media) return false
        return true
    }
    /**
     * The last pass and the sheets added since, if it was made for [d] and [e] with sheets that are all in [sh], in the same order,
     * with others in between or after (scripts insert `<style>`s among the page's). Rules keep their relative order, so an element no
     * added rule matches keeps its style.
     */
    fun earlier(d: Document, e: Env, sh: List<Pair<Stylesheet, String>>): Pair<Entry, List<Pair<Stylesheet, String>>>? {
        val x = entry ?: return null
        if (x.doc !== d || !sameEnv(x.env, e) || x.sheets.size >= sh.size || x.scoped.isNotEmpty()) return null
        val added = ArrayList<Pair<Stylesheet, String>>(); var i = 0
        for (s in sh) { val o = x.sheets.getOrNull(i); if (o != null && o.first === s.first && o.second == s.second) i++ else added.add(s) }
        return if (i == x.sheets.size) x to added else null
    }
    fun put(d: Document, v: Int, e: Env, sh: List<Pair<Stylesheet, String>>, se: StyleEngine, st: MutableMap<Element, ComputedStyle>, scoped: List<ScopedSheet> = emptyList()) { entry = Entry(d, v, e, ArrayList(sh), se, st, ArrayList(scoped)) }
    fun clear() { entry = null }
    private fun sameEnv(a: Env, b: Env) = a.vw == b.vw && a.vh == b.vh && a.darkMode == b.darkMode && a.resolution == b.resolution && a.rootFontSize == b.rootFontSize && a.deviceW == b.deviceW && a.deviceH == b.deviceH && a.scripting == b.scripting
    private fun sameSheets(a: List<Pair<Stylesheet, String>>, b: List<Pair<Stylesheet, String>>): Boolean {
        if (a.size != b.size) return false
        for (i in a.indices) if (a[i].first !== b[i].first || a[i].second != b[i].second) return false
        return true
    }
}

/** What a page's layouts cost, for the diagnostics log (plain counters, written under the page's lock). */
class LayoutStats {
    @JvmField var layouts = 0; @JvmField var styled = 0; @JvmField var elementsStyled = 0L
    @JvmField var styleNanos = 0L; @JvmField var boxNanos = 0L; @JvmField var layoutNanos = 0L; @JvmField var maxNanos = 0L
    @JvmField var blocks = 0L; @JvmField var lines = 0L
    /** Bytes the layouts' threads allocated in style, box building and layout (0 where the runtime can't say). */
    @JvmField var styleBytes = 0L; @JvmField var boxBytes = 0L; @JvmField var layoutBytes = 0L
    /** One line per pass for the first [MAX_PASSES] ones, if [trace] (the desktop harness): why the pass was as wide as it was. */
    @JvmField var trace = traceAll
    val passes = ArrayList<String>()
    /** [elements]: how many were matched against selectors, -1 when the styles were kept whole. */
    fun add(elements: Int, style: Long, box: Long, layout: Long, le: LayoutEngine?, why: String = "", bytes: LongArray? = null, total: Int = 0) {
        if (bytes != null) { styleBytes += bytes[0]; boxBytes += bytes[1]; layoutBytes += bytes[2] }
        if (trace && passes.size < MAX_PASSES) passes.add("pass ${layouts + 1}: $why; styled $elements of $total elements ${style / 1_000_000} ms${bytes?.let { " ${it[0] shr 10} KB" } ?: ""}, boxes ${box / 1_000_000} ms${bytes?.let { " ${it[1] shr 10} KB" } ?: ""}, layout ${layout / 1_000_000} ms${bytes?.let { " ${it[2] shr 10} KB" } ?: ""} (${le?.nBlocks ?: 0} block layouts)")
        layouts++; if (elements >= 0) { styled++; elementsStyled += elements }
        styleNanos += style; boxNanos += box; layoutNanos += layout; maxNanos = maxOf(maxNanos, style + box + layout)
        if (le != null) { blocks += le.nBlocks; lines += le.nLines }
    }
    companion object { private const val MAX_PASSES = 60; /** Set by the desktop harness before a page is made. */ @JvmField @Volatile var traceAll = false }
    fun summary() = "$layouts layouts (${(styleNanos + boxNanos + layoutNanos) / 1_000_000} ms, longest ${maxNanos / 1_000_000} ms): " +
        "$styled style passes over $elementsStyled elements ${styleNanos / 1_000_000} ms, boxes ${boxNanos / 1_000_000} ms, layout ${layoutNanos / 1_000_000} ms ($blocks block layouts, $lines lines)"
}
