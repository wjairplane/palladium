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

    fun layout(doc: Document, vw: Double, vh: Double, measurer: TextMeasurer, res: Resources = NoResources, env: Env = Env(vw, vh), extraSheets: List<Pair<Stylesheet, String>> = emptyList(), useEmbedded: Boolean = true): RenderTree {
        val se = StyleEngine(env)
        if (doc.quirks) se.add(UserAgent.quirksSheet, 0)
        if (useEmbedded) embeddedStyles(doc, se)
        for ((s, m) in extraSheets) se.add(s, 1, m)
        val styles = se.computeTree(doc)
        propagateOverflow(doc, styles)
        val builder = BoxBuilder(doc, styles, se, res)
        val root = builder.build()
        val le = LayoutEngine(measurer, res, vw, vh)
        if (root != null) le.layout(root)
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
