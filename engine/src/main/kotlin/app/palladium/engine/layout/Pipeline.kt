package app.palladium.engine.layout

import app.palladium.engine.css.*
import app.palladium.engine.dom.*
import app.palladium.engine.html.Html

class RenderTree(val doc: Document, val styles: Map<Element, ComputedStyle>, val root: BlockBox?, val engine: StyleEngine, val layout: LayoutEngine, val boxes: Map<Element, Box>)

object Pipeline {
    /** Collect author stylesheets embedded in the document (<style> and inline); linked sheets must be supplied by [extra]. */
    fun embeddedStyles(doc: Document, engine: StyleEngine) {
        val head = doc.documentElement ?: return
        for (e in sequenceOf(head) + head.descendants()) {
            if (e.isHtml("style") && (e.getAttribute("type")?.lowercase().let { it == null || it == "" || it == "text/css" })) {
                val media = e.getAttribute("media") ?: ""
                engine.add(CssParser.parse(e.textContent), 1, media)
            }
        }
    }

    fun layout(doc: Document, vw: Double, vh: Double, measurer: TextMeasurer, res: Resources = NoResources, env: Env = Env(vw, vh), extraSheets: List<Pair<Stylesheet, String>> = emptyList(), useEmbedded: Boolean = true,
               styleCache: StyleCache? = null, stats: LayoutStats? = null): RenderTree {
        val t0 = System.nanoTime()
        val cached = if (useEmbedded) null else styleCache?.get(doc, env, extraSheets)
        val se: StyleEngine; val styles: MutableMap<Element, ComputedStyle>
        if (cached != null) { se = cached.first; styles = cached.second }
        else {
            se = StyleEngine(env)
            if (doc.quirks) se.add(UserAgent.quirksSheet, 0)
            if (useEmbedded) embeddedStyles(doc, se)
            for ((s, m) in extraSheets) se.add(s, 1, m)
            val v = doc.styleVersion
            styles = se.computeTree(doc)
            propagateOverflow(doc, styles)
            if (!useEmbedded) styleCache?.put(doc, v, env, extraSheets, se, styles)
        }
        val t1 = System.nanoTime()
        val builder = BoxBuilder(doc, styles, se, res)
        val root = builder.build()
        val t2 = System.nanoTime()
        val le = LayoutEngine(measurer, res, vw, vh)
        if (root != null) le.layout(root)
        stats?.add(cached == null, styles.size, t1 - t0, t2 - t1, System.nanoTime() - t2, le)
        return RenderTree(doc, styles, root, se, le, builder.boxOf)
    }

    /** CSS Overflow 3: body's overflow propagates to the viewport when the root's is visible. */
    fun propagateOverflow(doc: Document, styles: Map<Element, ComputedStyle>) {
        val root = doc.documentElement ?: return
        val rs = styles[root] ?: return
        val body = doc.body?.let { styles[it] }
        if (rs.overflowX == "visible" && rs.overflowY == "visible") {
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
 * The last style pass of a page, reused by the next layout while nothing it depends on changed: the document's
 * [Document.styleVersion], the stylesheets (same objects, same media) and the environment. A layout for a new image, a text change
 * or a script's geometry read then skips style entirely (two thirds of a full layout of a large page). Callers serialize on the page.
 */
class StyleCache {
    private var doc: Document? = null; private var version = -1; private var env: Env? = null
    private var sheets: List<Pair<Stylesheet, String>> = emptyList()
    private var engine: StyleEngine? = null; private var styles: MutableMap<Element, ComputedStyle>? = null
    fun get(d: Document, e: Env, sh: List<Pair<Stylesheet, String>>): Pair<StyleEngine, MutableMap<Element, ComputedStyle>>? {
        if (d !== doc || d.styleVersion != version || !sameEnv(e) || !sameSheets(sh)) return null
        return engine!! to styles!!
    }
    fun put(d: Document, v: Int, e: Env, sh: List<Pair<Stylesheet, String>>, se: StyleEngine, st: MutableMap<Element, ComputedStyle>) {
        doc = d; version = v; env = e; sheets = ArrayList(sh); engine = se; styles = st
    }
    fun clear() { doc = null; engine = null; styles = null; sheets = emptyList() }
    private fun sameEnv(b: Env): Boolean { val a = env ?: return false
        return a.vw == b.vw && a.vh == b.vh && a.darkMode == b.darkMode && a.resolution == b.resolution && a.rootFontSize == b.rootFontSize && a.deviceW == b.deviceW && a.deviceH == b.deviceH && a.scripting == b.scripting }
    private fun sameSheets(b: List<Pair<Stylesheet, String>>): Boolean {
        if (b.size != sheets.size) return false
        for (i in b.indices) if (b[i].first !== sheets[i].first || b[i].second != sheets[i].second) return false
        return true
    }
}

/** What a page's layouts cost, for the diagnostics log (plain counters, written under the page's lock). */
class LayoutStats {
    @JvmField var layouts = 0; @JvmField var styled = 0; @JvmField var elementsStyled = 0L
    @JvmField var styleNanos = 0L; @JvmField var boxNanos = 0L; @JvmField var layoutNanos = 0L; @JvmField var maxNanos = 0L
    @JvmField var blocks = 0L; @JvmField var lines = 0L
    fun add(restyled: Boolean, elements: Int, style: Long, box: Long, layout: Long, le: LayoutEngine) {
        layouts++; if (restyled) { styled++; elementsStyled += elements }
        styleNanos += style; boxNanos += box; layoutNanos += layout; maxNanos = maxOf(maxNanos, style + box + layout)
        blocks += le.nBlocks; lines += le.nLines
    }
    fun summary() = "$layouts layouts (${(styleNanos + boxNanos + layoutNanos) / 1_000_000} ms, longest ${maxNanos / 1_000_000} ms): " +
        "$styled restyles of $elementsStyled elements ${styleNanos / 1_000_000} ms, boxes ${boxNanos / 1_000_000} ms, layout ${layoutNanos / 1_000_000} ms ($blocks block layouts, $lines lines)"
}
