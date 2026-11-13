package app.palladium.engine.paint

import app.palladium.engine.layout.FontSpec

/** Path geometry in user units. */
class PathData {
    val ops = ArrayList<Op>()
    sealed class Op {
        data class Move(val x: Double, val y: Double) : Op()
        data class Line(val x: Double, val y: Double) : Op()
        data class Quad(val x1: Double, val y1: Double, val x: Double, val y: Double) : Op()
        data class Cubic(val x1: Double, val y1: Double, val x2: Double, val y2: Double, val x: Double, val y: Double) : Op()
        object Close : Op()
    }
    var evenOdd = false
    fun moveTo(x: Double, y: Double) = apply { ops.add(Op.Move(x, y)) }
    fun lineTo(x: Double, y: Double) = apply { ops.add(Op.Line(x, y)) }
    fun quadTo(x1: Double, y1: Double, x: Double, y: Double) = apply { ops.add(Op.Quad(x1, y1, x, y)) }
    fun cubicTo(x1: Double, y1: Double, x2: Double, y2: Double, x: Double, y: Double) = apply { ops.add(Op.Cubic(x1, y1, x2, y2, x, y)) }
    fun close() = apply { ops.add(Op.Close) }
    fun isEmpty() = ops.isEmpty()

    fun rect(x: Double, y: Double, w: Double, h: Double) = apply { moveTo(x, y); lineTo(x + w, y); lineTo(x + w, y + h); lineTo(x, y + h); close() }

    /** Rounded rect; radii = [tlx, tly, trx, try, brx, bry, blx, bly]. */
    fun rrect(x: Double, y: Double, w: Double, h: Double, r: DoubleArray) = apply {
        val k = 0.5522847498
        val (tlx, tly, trx, tryy) = listOf(r[0], r[1], r[2], r[3]); val brx = r[4]; val bry = r[5]; val blx = r[6]; val bly = r[7]
        moveTo(x + tlx, y)
        lineTo(x + w - trx, y)
        if (trx > 0 || tryy > 0) cubicTo(x + w - trx + trx * k, y, x + w, y + tryy - tryy * k, x + w, y + tryy)
        lineTo(x + w, y + h - bry)
        if (brx > 0 || bry > 0) cubicTo(x + w, y + h - bry + bry * k, x + w - brx + brx * k, y + h, x + w - brx, y + h)
        lineTo(x + blx, y + h)
        if (blx > 0 || bly > 0) cubicTo(x + blx - blx * k, y + h, x, y + h - bly + bly * k, x, y + h - bly)
        lineTo(x, y + tly)
        if (tlx > 0 || tly > 0) cubicTo(x, y + tly - tly * k, x + tlx - tlx * k, y, x + tlx, y)
        close()
    }

    fun ellipse(cx: Double, cy: Double, rx: Double, ry: Double) = rrect(cx - rx, cy - ry, rx * 2, ry * 2, doubleArrayOf(rx, ry, rx, ry, rx, ry, rx, ry))

    /** SVG elliptical arc to (x,y) from current point (x0,y0). */
    fun arcTo(x0: Double, y0: Double, rx0: Double, ry0: Double, angleDeg: Double, largeArc: Boolean, sweep: Boolean, x: Double, y: Double) {
        var rx = Math.abs(rx0); var ry = Math.abs(ry0)
        if (rx == 0.0 || ry == 0.0) { lineTo(x, y); return }
        val phi = Math.toRadians(angleDeg)
        val cosPhi = Math.cos(phi); val sinPhi = Math.sin(phi)
        val dx2 = (x0 - x) / 2; val dy2 = (y0 - y) / 2
        val x1p = cosPhi * dx2 + sinPhi * dy2; val y1p = -sinPhi * dx2 + cosPhi * dy2
        var lambda = (x1p * x1p) / (rx * rx) + (y1p * y1p) / (ry * ry)
        if (lambda > 1) { val s = Math.sqrt(lambda); rx *= s; ry *= s }
        val sign = if (largeArc == sweep) -1 else 1
        val num = rx * rx * ry * ry - rx * rx * y1p * y1p - ry * ry * x1p * x1p
        val den = rx * rx * y1p * y1p + ry * ry * x1p * x1p
        val coef = sign * Math.sqrt(Math.max(0.0, num / den))
        val cxp = coef * (rx * y1p / ry); val cyp = coef * -(ry * x1p / rx)
        val cx = cosPhi * cxp - sinPhi * cyp + (x0 + x) / 2
        val cy = sinPhi * cxp + cosPhi * cyp + (y0 + y) / 2
        fun ang(ux: Double, uy: Double, vx: Double, vy: Double): Double { val a = Math.atan2(ux * vy - uy * vx, ux * vx + uy * vy); return a }
        val th1 = ang(1.0, 0.0, (x1p - cxp) / rx, (y1p - cyp) / ry)
        var dth = ang((x1p - cxp) / rx, (y1p - cyp) / ry, (-x1p - cxp) / rx, (-y1p - cyp) / ry)
        if (!sweep && dth > 0) dth -= 2 * Math.PI else if (sweep && dth < 0) dth += 2 * Math.PI
        val segs = Math.ceil(Math.abs(dth) / (Math.PI / 2)).toInt().coerceAtLeast(1)
        val delta = dth / segs
        val t = 4.0 / 3.0 * Math.tan(delta / 4)
        var th = th1
        for (i in 0 until segs) {
            val c1 = Math.cos(th); val s1 = Math.sin(th); val c2 = Math.cos(th + delta); val s2 = Math.sin(th + delta)
            fun px(cx_: Double, sy_: Double) = cosPhi * rx * cx_ - sinPhi * ry * sy_ + cx
            fun py(cx_: Double, sy_: Double) = sinPhi * rx * cx_ + cosPhi * ry * sy_ + cy
            cubicTo(px(c1 - t * s1, s1 + t * c1), py(c1 - t * s1, s1 + t * c1), px(c2 + t * s2, s2 - t * c2), py(c2 + t * s2, s2 - t * c2), px(c2, s2), py(c2, s2))
            th += delta
        }
    }
}

sealed class Paint {
    data class Solid(val color: Int) : Paint()
    /** Gradient stops: offsets in [0,1] (may exceed for repeating); colors ARGB. */
    class Linear(val x0: Double, val y0: Double, val x1: Double, val y1: Double, val offsets: DoubleArray, val colors: IntArray, val repeat: Boolean) : Paint()
    /** Radial with elliptical radii (rx, ry). */
    class Radial(val cx: Double, val cy: Double, val rx: Double, val ry: Double, val offsets: DoubleArray, val colors: IntArray, val repeat: Boolean) : Paint()
    class Conic(val cx: Double, val cy: Double, val startDeg: Double, val offsets: DoubleArray, val colors: IntArray, val repeat: Boolean) : Paint()
    class Pattern(val image: Any, val x: Double, val y: Double, val w: Double, val h: Double, val repeatX: Boolean, val repeatY: Boolean) : Paint()
}

class Stroke(val width: Double, val cap: String = "butt", val join: String = "miter", val dashes: DoubleArray? = null, val dashOffset: Double = 0.0, val miter: Double = 4.0)

/** Drawing backend. All coordinates are in CSS px under the current transform. */
interface Gfx {
    fun save()
    fun restore()
    fun translate(dx: Double, dy: Double)
    /** Multiply current matrix by [a b c d e f] (x' = a*x + c*y + e, y' = b*x + d*y + f). */
    fun concat(a: Double, b: Double, c: Double, d: Double, e: Double, f: Double)
    fun clipRect(x: Double, y: Double, w: Double, h: Double)
    fun clipPath(p: PathData)
    /** Begin an offscreen layer composited with [alpha] (and optional 4x5 color matrix) at the matching restore(). */
    fun saveLayer(alpha: Double, colorMatrix: FloatArray? = null, blur: Double = 0.0)
    fun fillRect(x: Double, y: Double, w: Double, h: Double, color: Int)
    fun fillPath(p: PathData, paint: Paint)
    fun strokePath(p: PathData, paint: Paint, stroke: Stroke)
    fun drawText(text: String, x: Double, baselineY: Double, font: FontSpec, color: Int, letterSpacing: Double = 0.0)
    fun drawImage(image: Any, sx: Double, sy: Double, sw: Double, sh: Double, dx: Double, dy: Double, dw: Double, dh: Double, smooth: Boolean = true)
    /** Blurred shadow of a rounded rect (outer). */
    fun drawShadow(p: PathData, color: Int, blur: Double)
    /** While enabled, drawing multiplies the destination alpha by the source alpha (CSS mask / DST_IN). */
    fun setMaskMode(on: Boolean) {}
    /** Hit-testing hook: the painter announces the area of [box] being painted. No-op for drawing backends. */
    fun hitArea(x: Double, y: Double, w: Double, h: Double, target: Any?) {}
    /** Image intrinsic size for handles. */
    fun imageSize(image: Any): Pair<Double, Double>? = null
}

/** Passes drawing to [g] and counts text runs and images drawn: a frame with any is the page's first contentful paint. */
class ContentCountingGfx(private val g: Gfx) : Gfx by g {
    var content = 0; private set
    override fun drawText(text: String, x: Double, baselineY: Double, font: FontSpec, color: Int, letterSpacing: Double) { if (text.isNotBlank()) content++; g.drawText(text, x, baselineY, font, color, letterSpacing) }
    override fun drawImage(image: Any, sx: Double, sy: Double, sw: Double, sh: Double, dx: Double, dy: Double, dw: Double, dh: Double, smooth: Boolean) { content++; g.drawImage(image, sx, sy, sw, sh, dx, dy, dw, dh, smooth) }
}
