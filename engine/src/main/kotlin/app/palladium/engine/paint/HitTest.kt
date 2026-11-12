package app.palladium.engine.paint

import app.palladium.engine.dom.*
import app.palladium.engine.layout.*

/** A Gfx that draws nothing and records the topmost hit target at a point. */
class HitGfx(private val px: Double, private val py: Double) : Gfx {
    private class State(var m: DoubleArray, var clipped: Boolean)
    private val stack = ArrayList<State>()
    private var cur = State(doubleArrayOf(1.0, 0.0, 0.0, 1.0, 0.0, 0.0), false)
    var hit: Any? = null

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
    override fun hitArea(x: Double, y: Double, w: Double, h: Double, target: Any?) {
        if (target == null || cur.clipped) return
        if (target is Element && pointerNone(target)) return
        if (inside(x, y, w, h)) hit = target
    }
    var pointerNone: (Element) -> Boolean = { false }
}

object HitTest {
    /** Returns the topmost DOM node at document-viewport point (x,y) (viewport coords, scroll applied by painter options). */
    fun at(tree: RenderTree, painterFactory: () -> Painter, x: Double, y: Double, full: Boolean = false): Node? {
        val g = HitGfx(x, y)
        g.pointerNone = { e -> tree.styles[e]?.pointerEvents == "none" }
        // [full]: really paint into the hit Gfx (the slow way, for comparing against the fast path in tests and the HitCompare harness)
        painterFactory().also { if (!full) { it.hitOnly = true; it.hitX = x; it.hitY = y } }.paint(g)
        return g.hit as? Node
    }
}
