package app.palladium.engine.paint

import app.palladium.engine.dom.*
import app.palladium.engine.layout.*

/** A Gfx that draws nothing and records the topmost hit target at a point. */
class HitGfx(private val px: Double, private val py: Double) : Gfx {
    private class State(var m: DoubleArray, var clipped: Boolean)
    private val stack = ArrayList<State>()
    private var cur = State(doubleArrayOf(1.0, 0.0, 0.0, 1.0, 0.0, 0.0), false)
    var hit: Any? = null
    /** Where in the hit area's local coordinates the point lies, when it was last set (the seek bar of a media element needs it). */
    var hitLocalX = 0.0
    /** False: a point inside an iframe gives the `<iframe>` element itself, not a node of its document. */
    var intoFrames = true
    /** The hit point in the current local coordinates, or null if the transform cannot be inverted (what frames hit-test with). */
    fun localPoint(): Pair<Double, Double>? = local()
    /** A clip already excluded the point. */
    val clippedNow: Boolean get() = cur.clipped

    override fun save() { stack.add(State(cur.m.copyOf(), cur.clipped)) }
    override fun restore() { if (stack.isNotEmpty()) cur = stack.removeAt(stack.size - 1) }
    override fun saveLayer(alpha: Double, colorMatrix: FloatArray?, blur: Double) = save()
    override fun translate(dx: Double, dy: Double) = concat(1.0, 0.0, 0.0, 1.0, dx, dy)
    override fun concat(a: Double, b: Double, c: Double, d: Double, e: Double, f: Double) {
        val m = cur.m
        cur.m = doubleArrayOf(m[0] * a + m[2] * b, m[1] * a + m[3] * b, m[0] * c + m[2] * d, m[1] * c + m[3] * d, m[0] * e + m[2] * f + m[4], m[1] * e + m[3] * f + m[5])
    }
    /** Point in local coordinates. */
    private fun local(): Pair<Double, Double>? {
        val m = cur.m
        val det = m[0] * m[3] - m[1] * m[2]
        if (det == 0.0) return null
        val x = px - m[4]; val y = py - m[5]
        return ((m[3] * x - m[2] * y) / det) to ((-m[1] * x + m[0] * y) / det)
    }
    private fun inside(x: Double, y: Double, w: Double, h: Double): Boolean { val (lx, ly) = local() ?: return false; return lx >= x && lx < x + w && ly >= y && ly < y + h }
    override fun clipRect(x: Double, y: Double, w: Double, h: Double) { if (!inside(x, y, w, h)) cur.clipped = true }
    override fun clipPath(p: PathData) {
        val (x0, y0, x1, y1) = bounds(p)
        if (!inside(x0, y0, x1 - x0, y1 - y0)) cur.clipped = true
    }
    private fun bounds(p: PathData): List<Double> {
        var x0 = Double.MAX_VALUE; var y0 = Double.MAX_VALUE; var x1 = -Double.MAX_VALUE; var y1 = -Double.MAX_VALUE
        for (o in p.ops) { val (x, y) = when (o) { is PathData.Op.Move -> o.x to o.y; is PathData.Op.Line -> o.x to o.y; is PathData.Op.Cubic -> o.x to o.y; is PathData.Op.Quad -> o.x to o.y; else -> continue }; x0 = minOf(x0, x); y0 = minOf(y0, y); x1 = maxOf(x1, x); y1 = maxOf(y1, y) }
        return listOf(x0, y0, x1, y1)
    }
    override fun fillRect(x: Double, y: Double, w: Double, h: Double, color: Int) {}
    override fun fillPath(p: PathData, paint: Paint) {}
    override fun strokePath(p: PathData, paint: Paint, stroke: Stroke) {}
    override fun drawText(text: String, x: Double, baselineY: Double, font: FontSpec, color: Int, letterSpacing: Double) {}
    override fun drawImage(image: Any, sx: Double, sy: Double, sw: Double, sh: Double, dx: Double, dy: Double, dw: Double, dh: Double, smooth: Boolean) {}
    override fun drawShadow(p: PathData, color: Int, blur: Double) {}
    /** Debugging: every hit area handed in, with its rect in viewport coordinates and whether a clip already excluded the point. */
    var trace: ((target: Any?, x: Double, y: Double, w: Double, h: Double, clipped: Boolean) -> Unit)? = null
    override fun hitArea(x: Double, y: Double, w: Double, h: Double, target: Any?) {
        trace?.let { t -> val m = cur.m; t(target, m[0] * x + m[2] * y + m[4], m[1] * x + m[3] * y + m[5], w * m[0], h * m[3], cur.clipped) }
        if (target == null || cur.clipped) return
        // pointer-events:none lets the point through to what is below: for inline content that is the enclosing inline element, whose box contains it
        // (Wikipedia's reference number is `<a><span style="pointer-events:none">1</span></a>`: the tap belongs to the link)
        val t = if (target is Element && pointerNone(target)) (passThrough(target) ?: return) else target
        if (inside(x, y, w, h)) { hit = t; hitLocalX = local()?.first ?: 0.0 }
    }
    var pointerNone: (Element) -> Boolean = { false }
    /** For an inline element that takes no pointer events: the nearest enclosing inline element that does, else null. */
    var passThrough: (Element) -> Element? = { null }
}

object HitTest {
    /** The media control the last [at] call found under the point (null if it did not hit one): the tap that follows reads it. */
    @Volatile var lastMedia: app.palladium.engine.media.MediaHit? = null

    /** Returns the topmost DOM node at document-viewport point (x,y) (viewport coords, scroll applied by painter options). */
    fun at(tree: RenderTree, painterFactory: () -> Painter, x: Double, y: Double, full: Boolean = false, intoFrames: Boolean = true): Node? {
        val g = HitGfx(x, y)
        g.intoFrames = intoFrames
        g.pointerNone = { e -> tree.styles[e]?.pointerEvents == "none" }
        g.passThrough = { e ->
            var cur: Element = e; var found: Element? = null
            while (found == null && tree.styles[cur]?.display == "inline") {
                val p = cur.parent as? Element ?: break
                if (tree.styles[p]?.display != "inline") break
                if (tree.styles[p]?.pointerEvents != "none") found = p else cur = p
            }
            found
        }
        // [full]: really paint into the hit Gfx (the slow way, for comparing against the fast path in tests and the HitCompare harness)
        painterFactory().also { if (!full) { it.hitOnly = true; it.hitX = x; it.hitY = y } }.paint(g)
        val h = g.hit
        if (h is app.palladium.engine.media.MediaControlTarget) {
            val f = if (h.seekW > 0) ((g.hitLocalX - h.seekX) / h.seekW).coerceIn(0.0, 1.0) else 0.0
            lastMedia = app.palladium.engine.media.MediaHit(h.element, h.kind, f)
            return h.element
        }
        lastMedia = null
        return h as? Node
    }
}
