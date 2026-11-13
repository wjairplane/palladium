package app.palladium.engine.layout

import app.palladium.engine.dom.Element
import app.palladium.engine.paint.PaintHost
import app.palladium.engine.paint.PaintOptions
import app.palladium.engine.paint.Painter
import kotlin.math.max
import kotlin.math.min

class Rect(val x: Double, val y: Double, val w: Double, val h: Double) {
    val right get() = x + w
    val bottom get() = y + h
    fun intersect(o: Rect): Rect? {
        val x0 = max(x, o.x); val y0 = max(y, o.y); val x1 = min(right, o.right); val y1 = min(bottom, o.bottom)
        return if (x1 < x0 || y1 < y0) null else Rect(x0, y0, x1 - x0, y1 - y0)
    }
    fun move(dx: Double, dy: Double) = Rect(x + dx, y + dy, w, h)
    companion object {
        val ZERO = Rect(0.0, 0.0, 0.0, 0.0)
        fun union(l: List<Rect>): Rect {
            if (l.isEmpty()) return ZERO
            val x0 = l.minOf { it.x }; val y0 = l.minOf { it.y }
            return Rect(x0, y0, l.maxOf { it.right } - x0, l.maxOf { it.bottom } - y0)
        }
    }
}

/**
 * Element geometry as scripts see it (CSSOM View), read off a laid-out [RenderTree], in CSS px.
 * "Page" coordinates are document coordinates (scroll-independent); "viewport" coordinates subtract the page scroll.
 * Not modelled: sticky offsets, 3D transforms, scrollbar widths (none are drawn), fragmentation across columns.
 */
class Geometry(val tree: RenderTree, private val viewportW: Double, private val viewportH: Double) {
    private val painter = Painter(tree, tree.layout.measurer, object : PaintHost {}, PaintOptions())
    private val inlineCache = java.util.IdentityHashMap<InlineBox, List<Rect>>()
    private val doc = tree.doc

    fun box(e: Element): Box? = tree.boxes[e]
    fun isRendered(e: Element) = tree.boxes[e] != null
    /** The element whose box is the page scroller: the root, or the body in quirks mode. */
    fun isScrollingElement(e: Element) = if (doc.quirks) e === doc.body else e === doc.documentElement

    // ---------------------------------------------------------------- coordinate mapping
    /**
     * Maps points (x0,y0,x1,y1,...) from [b]'s border-box space up to page space.
     * [transforms]: apply CSS transforms of [b] and its ancestors; [scrolled]: apply the scroll offsets of overflow ancestors.
     * Returns true if the box is fixed-positioned (then its page position is really relative to the viewport).
     */
    private fun map(b: Box, pts: DoubleArray, transforms: Boolean, scrolled: Boolean): Boolean {
        var fixed = false
        var c: Box? = b
        while (c != null) {
            if (c.isFixedPos) fixed = true
            if (transforms) painter.transformMatrix(c)?.let { m -> apply(m, pts) }
            shift(pts, c.x + c.relX, c.y + c.relY)
            val p = c.parent
            if (p != null) {
                shift(pts, p.childOffsetX, p.childOffsetY)
                val el = p.element
                // a scrolled box moves its in-flow content; out-of-flow boxes whose containing block lies outside it stay put
                if (scrolled && el != null && p is BlockBox && p.style.clipsOverflow && !(c.isOutOfFlow && (c.containingBlock == null || !within(p, c.containingBlock!!)))) shift(pts, -el.scrollLeft, -el.scrollTop)
            }
            c = p
        }
        return fixed
    }
    private fun within(a: Box, b: Box): Boolean { var x: Box? = b; while (x != null) { if (x === a) return true; x = x.parent }; return false }
    private fun apply(m: DoubleArray, p: DoubleArray) {
        var i = 0
        while (i < p.size) { val x = p[i]; val y = p[i + 1]; p[i] = m[0] * x + m[2] * y + m[4]; p[i + 1] = m[1] * x + m[3] * y + m[5]; i += 2 }
    }
    private fun shift(p: DoubleArray, dx: Double, dy: Double) { if (dx == 0.0 && dy == 0.0) return; var i = 0; while (i < p.size) { p[i] += dx; p[i + 1] += dy; i += 2 } }
    private fun bounds(p: DoubleArray): Rect {
        var x0 = Double.MAX_VALUE; var y0 = Double.MAX_VALUE; var x1 = -Double.MAX_VALUE; var y1 = -Double.MAX_VALUE
        var i = 0
        while (i < p.size) { x0 = min(x0, p[i]); x1 = max(x1, p[i]); y0 = min(y0, p[i + 1]); y1 = max(y1, p[i + 1]); i += 2 }
        return Rect(x0, y0, x1 - x0, y1 - y0)
    }
    private fun corners(r: Rect) = doubleArrayOf(r.x, r.y, r.right, r.y, r.right, r.bottom, r.x, r.bottom)

    /** Rect of a box-local rectangle in page space; fixed boxes report viewport-anchored positions (see [Fixed]). */
    private fun mapRect(b: Box, r: Rect, transforms: Boolean, scrolled: Boolean): Pair<Rect, Boolean> {
        val p = corners(r); val fixed = map(b, p, transforms, scrolled)
        return bounds(p) to fixed
    }

    // ---------------------------------------------------------------- inline boxes
    /** One rect per line box in the inline's container, in the container's content space, then mapped like a block's. */
    private fun inlineLocal(b: InlineBox): List<Rect> = inlineCache.getOrPut(b) {
        var host: Box? = b.parent
        while (host != null && host !is BlockBox) host = host.parent
        val container = host as? BlockBox ?: return@getOrPut emptyList()
        val m = tree.layout.measurer
        fun owned(x: Box?): Boolean { var q = x; while (q != null && q !== container) { if (q === b) return true; q = q.parent }; return false }
        val out = ArrayList<Rect>()
        for (line in container.lines) {
            val rs = ArrayList<Rect>()
            for (f in line.fragments) when (f) {
                is TextFragment -> if (owned(f.box)) { val font = fontOf(f.style); rs.add(Rect(f.x, f.y, f.w, m.ascent(font) + m.descent(font))) }
                is AtomicFragment -> if (owned(f.box)) rs.add(Rect(f.x + f.box.ml, f.y + f.box.mt, f.box.w, f.box.h))
                is InlineEdgeFragment -> if (owned(f.box)) { val l = if (f.first) f.box.ml else 0.0; val r = if (f.last) f.box.mr else 0.0; rs.add(Rect(f.x + l, f.y, max(0.0, f.w - l - r), f.h)) }
            }
            if (rs.isNotEmpty()) out.add(Rect.union(rs))
        }
        out
    }

    private fun lineRectsToPage(b: InlineBox, transforms: Boolean, scrolled: Boolean): List<Pair<Rect, Boolean>> {
        var host: Box? = b.parent
        while (host != null && host !is BlockBox) host = host.parent
        val container = host ?: return emptyList()
        val local = inlineLocal(b)
        if (local.isEmpty()) return listOf(mapRect(container, Rect(container.childOffsetX, container.childOffsetY, 0.0, 0.0), transforms, scrolled))   // empty inline: a point at its container
        return local.map { r -> mapRect(container, r.move(container.childOffsetX, container.childOffsetY), transforms, scrolled) }
    }

    // ---------------------------------------------------------------- rects
    /** Border-box rects of [e] in page space (one per line for inlines), untransformed and unscrolled; empty if not rendered. */
    fun layoutRects(e: Element): List<Rect> {
        val b = box(e) ?: return emptyList()
        return if (b is InlineBox) lineRectsToPage(b, false, false).map { it.first } else listOf(mapRect(b, Rect(0.0, 0.0, b.w, b.h), false, false).first)
    }

    /** getClientRects(): border-box rects in viewport coordinates, transforms and scrolling applied. */
    fun clientRects(e: Element, scrollX: Double, scrollY: Double): List<Rect> {
        val b = box(e) ?: return emptyList()
        val raw = if (b is InlineBox) lineRectsToPage(b, true, true) else listOf(mapRect(b, Rect(0.0, 0.0, b.w, b.h), true, true))
        return raw.map { (r, fixed) -> if (fixed) r else r.move(-scrollX, -scrollY) }
    }

    fun boundingClientRect(e: Element, scrollX: Double, scrollY: Double): Rect = Rect.union(clientRects(e, scrollX, scrollY))

    /** Padding box of a block in viewport coordinates (the clip rect of an overflow ancestor, the root of an observer). */
    fun paddingRect(e: Element, scrollX: Double, scrollY: Double): Rect? {
        val b = box(e) as? BlockBox ?: return null
        val (r, fixed) = mapRect(b, Rect(b.bl, b.bt, max(0.0, b.w - b.bl - b.br), max(0.0, b.h - b.bt - b.bb)), true, true)
        return if (fixed) r else r.move(-scrollX, -scrollY)
    }

    // ---------------------------------------------------------------- offset*
    fun offsetParent(e: Element): Element? {
        val b = box(e) ?: return null
        if (e === doc.body || e === doc.documentElement || b.style.position == "fixed") return null
        var p = e.parent
        while (p is Element) {
            if (p === doc.body) return p
            val cs = tree.styles[p]
            if (cs != null && (cs.position != "static" || (b.style.position == "static" && p.isHtml("td", "th", "table"))) && box(p) != null) return p
            p = p.parent
        }
        return doc.body
    }

    /** (offsetLeft, offsetTop), relative to the offsetParent's padding edge (or the page origin for body/none). */
    fun offsetPos(e: Element): Pair<Double, Double> {
        val first = layoutRects(e).firstOrNull() ?: return 0.0 to 0.0
        val op = offsetParent(e)
        val ob = op?.let { box(it) }
        if (op == null || op === doc.body || ob == null) return first.x to first.y
        val o = layoutRects(op).firstOrNull() ?: return first.x to first.y
        return first.x - (o.x + ob.bl) to first.y - (o.y + ob.bt)
    }

    /** (offsetWidth, offsetHeight): the border box, or the bounding box of an inline's line rects. */
    fun offsetSize(e: Element): Pair<Double, Double> {
        val b = box(e) ?: return 0.0 to 0.0
        if (b is InlineBox) return Rect.union(layoutRects(e)).let { it.w to it.h }
        return b.w to b.h
    }

    // ---------------------------------------------------------------- client*/scroll*
    /** (clientLeft, clientTop, clientWidth, clientHeight); the page scroller's are the viewport's. */
    fun client(e: Element): DoubleArray {
        if (isScrollingElement(e) && box(e) != null) return doubleArrayOf(0.0, 0.0, viewportW, viewportH)
        val b = box(e) ?: return DoubleArray(4)
        if (b is InlineBox) return DoubleArray(4)
        return doubleArrayOf(b.bl, b.bt, max(0.0, b.w - b.bl - b.br), max(0.0, b.h - b.bt - b.bb))
    }

    /** (scrollWidth, scrollHeight). */
    fun scrollSize(e: Element): Pair<Double, Double> {
        val b = box(e) ?: return 0.0 to 0.0
        val c = client(e)
        if (isScrollingElement(e)) { val r = tree.root; return if (r == null) c[2] to c[3] else max(max(r.scrollW, r.w), viewportW) to max(max(r.scrollH, r.h), viewportH) }
        if (b !is BlockBox) return c[2] to c[3]
        // overflowing content: the farthest edge of anything inside, measured from the padding box
        val ex = extent(b, true); val ey = extent(b, false)
        return max(max(c[2], b.scrollW + b.pl + b.pr), ex - b.bl) to max(max(c[3], b.scrollH - b.bt - b.bb), ey - b.bt)
    }

    /** Farthest right/bottom edge of [b]'s contents in b's border-box space; nested overflow containers clip theirs. */
    private fun extent(b: BlockBox, horiz: Boolean): Double {
        fun go(x: Box, ox: Double, oy: Double): Double {
            val bx = ox + x.x + x.relX; val by = oy + x.y + x.relY
            var m = if (horiz) bx + x.w else by + x.h
            if (x is BlockBox && x.style.clipsOverflow) return m
            val cx = bx + x.childOffsetX; val cy = by + x.childOffsetY
            for (c in x.children) m = max(m, go(c, cx, cy))
            if (x is BlockBox) for (l in x.lines) for (f in l.fragments) m = max(m, if (horiz) cx + f.x + f.w else cy + f.y + f.h)
            return m
        }
        var m = 0.0
        for (c in b.children) m = max(m, go(c, b.childOffsetX, b.childOffsetY))
        for (l in b.lines) for (f in l.fragments) m = max(m, if (horiz) b.childOffsetX + f.x + f.w else b.childOffsetY + f.y + f.h)
        return m
    }

    /** Largest scrollLeft/scrollTop of an overflow container. */
    fun maxScroll(e: Element): Pair<Double, Double> {
        val b = box(e) as? BlockBox ?: return 0.0 to 0.0
        if (!b.style.clipsOverflow) return 0.0 to 0.0
        val c = client(e); val s = scrollSize(e)
        return max(0.0, s.first - c[2]) to max(0.0, s.second - c[3])
    }

    companion object {
        fun of(tree: RenderTree, viewportW: Double, viewportH: Double) = Geometry(tree, viewportW, viewportH)
    }
}
