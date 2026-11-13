package app.palladium.browser

import android.graphics.*
import app.palladium.engine.layout.FontSpec
import app.palladium.engine.paint.Gfx
import app.palladium.engine.paint.PathData
import app.palladium.engine.paint.Stroke
import kotlin.math.max

class AndroidGfx(private val c: Canvas, private val measurer: AndroidMeasurer) : Gfx {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val m = Matrix()
    private val vals = FloatArray(9)

    override fun save() { c.save() }
    override fun restore() { if (c.saveCount > 1) c.restore() }
    override fun translate(dx: Double, dy: Double) = c.translate(dx.toFloat(), dy.toFloat())
    override fun concat(a: Double, b: Double, c2: Double, d: Double, e: Double, f: Double) {
        vals[0] = a.toFloat(); vals[1] = c2.toFloat(); vals[2] = e.toFloat(); vals[3] = b.toFloat(); vals[4] = d.toFloat(); vals[5] = f.toFloat(); vals[6] = 0f; vals[7] = 0f; vals[8] = 1f
        m.setValues(vals); c.concat(m)
    }
    override fun clipRect(x: Double, y: Double, w: Double, h: Double) { c.clipRect(x.toFloat(), y.toFloat(), (x + w).toFloat(), (y + h).toFloat()) }
    override fun clipPath(p: PathData) { c.clipPath(path(p)) }
    override fun saveLayer(alpha: Double, colorMatrix: FloatArray?, blur: Double) {
        val p = Paint()
        p.alpha = (alpha * 255).toInt().coerceIn(0, 255)
        if (colorMatrix != null) p.colorFilter = ColorMatrixColorFilter(colorMatrix)
        c.saveLayer(null, p)
    }
    private var maskDepth = 0
    override fun setMaskMode(on: Boolean) {
        if (on) { c.saveLayer(null, Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) }); maskDepth++ }
        else if (maskDepth > 0) { c.restore(); maskDepth-- }
    }
    override fun fillRect(x: Double, y: Double, w: Double, h: Double, color: Int) {
        fill.shader = null; fill.color = color
        c.drawRect(x.toFloat(), y.toFloat(), (x + w).toFloat(), (y + h).toFloat(), fill)
    }

    private fun path(p: PathData): Path {
        val out = Path()
        out.fillType = if (p.evenOdd) Path.FillType.EVEN_ODD else Path.FillType.WINDING
        for (o in p.ops) when (o) {
            is PathData.Op.Move -> out.moveTo(o.x.toFloat(), o.y.toFloat())
            is PathData.Op.Line -> out.lineTo(o.x.toFloat(), o.y.toFloat())
            is PathData.Op.Quad -> out.quadTo(o.x1.toFloat(), o.y1.toFloat(), o.x.toFloat(), o.y.toFloat())
            is PathData.Op.Cubic -> out.cubicTo(o.x1.toFloat(), o.y1.toFloat(), o.x2.toFloat(), o.y2.toFloat(), o.x.toFloat(), o.y.toFloat())
            PathData.Op.Close -> out.close()
        }
        return out
    }

    private fun stops(o: DoubleArray, cs: IntArray): Pair<FloatArray, IntArray> {
        val f = FloatArray(o.size); var last = -1f
        for (i in o.indices) { var v = o[i].toFloat(); if (v < last) v = last; f[i] = v; last = v }
        return f to cs
    }

    private fun apply(p: Paint, paint: app.palladium.engine.paint.Paint): Boolean {
        p.shader = null
        when (paint) {
            is app.palladium.engine.paint.Paint.Solid -> { p.color = paint.color }
            is app.palladium.engine.paint.Paint.Linear -> {
                val (f, cs) = stops(paint.offsets, paint.colors)
                p.color = Color.BLACK
                p.shader = LinearGradient(paint.x0.toFloat(), paint.y0.toFloat(), paint.x1.toFloat(), paint.y1.toFloat(), cs, normalize(f), if (paint.repeat) Shader.TileMode.REPEAT else Shader.TileMode.CLAMP)
            }
            is app.palladium.engine.paint.Paint.Radial -> {
                val (f, cs) = stops(paint.offsets, paint.colors)
                p.color = Color.BLACK
                val sh = RadialGradient(paint.cx.toFloat(), paint.cy.toFloat(), max(0.01, paint.rx).toFloat(), cs, normalize(f), if (paint.repeat) Shader.TileMode.REPEAT else Shader.TileMode.CLAMP)
                if (paint.ry != paint.rx) { val mm = Matrix(); mm.setScale(1f, (paint.ry / paint.rx).toFloat(), paint.cx.toFloat(), paint.cy.toFloat()); sh.setLocalMatrix(mm) }
                p.shader = sh
            }
            is app.palladium.engine.paint.Paint.Conic -> {
                val (f, cs) = stops(paint.offsets, paint.colors)
                p.color = Color.BLACK
                val sh = SweepGradient(paint.cx.toFloat(), paint.cy.toFloat(), cs, normalize(f))
                val mm = Matrix(); mm.setRotate((paint.startDeg - 90).toFloat(), paint.cx.toFloat(), paint.cy.toFloat()); sh.setLocalMatrix(mm)
                p.shader = sh
            }
            is app.palladium.engine.paint.Paint.Pattern -> return false
        }
        return true
    }
    private fun normalize(f: FloatArray): FloatArray = f.map { it.coerceIn(0f, 1f) }.toFloatArray()

    override fun fillPath(p: PathData, paint: app.palladium.engine.paint.Paint) { if (apply(fill, paint)) c.drawPath(path(p), fill) }

    override fun strokePath(p: PathData, paint: app.palladium.engine.paint.Paint, stroke: Stroke) {
        if (!apply(this.stroke, paint)) return
        val s = this.stroke
        s.strokeWidth = stroke.width.toFloat()
        s.strokeCap = when (stroke.cap) { "round" -> Paint.Cap.ROUND; "square" -> Paint.Cap.SQUARE; else -> Paint.Cap.BUTT }
        s.strokeJoin = when (stroke.join) { "round" -> Paint.Join.ROUND; "bevel" -> Paint.Join.BEVEL; else -> Paint.Join.MITER }
        s.strokeMiter = stroke.miter.toFloat()
        s.pathEffect = stroke.dashes?.let { d -> val arr = if (d.size % 2 == 1) (d + d) else d; DashPathEffect(arr.map { max(0.01, it).toFloat() }.toFloatArray(), stroke.dashOffset.toFloat()) }
        c.drawPath(path(p), s)
        s.pathEffect = null
    }

    /** Copies of the measurer's paints: setting color and letter spacing on the shared ones would change what other threads measure meanwhile. */
    private val textPaints = HashMap<FontSpec, Paint>()
    override fun drawText(text: String, x: Double, baselineY: Double, font: FontSpec, color: Int, letterSpacing: Double) {
        val p = textPaints.getOrPut(font) { Paint(measurer.paintFor(font)) }
        p.color = color
        p.letterSpacing = if (letterSpacing != 0.0) (letterSpacing / font.size).toFloat() else 0f
        c.drawText(text, x.toFloat(), baselineY.toFloat(), p)
    }

    override fun drawImage(image: Any, sx: Double, sy: Double, sw: Double, sh: Double, dx: Double, dy: Double, dw: Double, dh: Double, smooth: Boolean) {
        val b = image as? Bitmap ?: return
        if (b.isRecycled) return
        rect.set(dx.toFloat(), dy.toFloat(), (dx + dw).toFloat(), (dy + dh).toFloat())
        c.drawBitmap(b, Rect(sx.toInt(), sy.toInt(), (sx + sw).toInt(), (sy + sh).toInt()), rect, bmpPaint)
    }
    override fun imageSize(image: Any): Pair<Double, Double>? = (image as? Bitmap)?.let { it.width.toDouble() to it.height.toDouble() }

    override fun drawShadow(p: PathData, color: Int, blur: Double) {
        fill.shader = null; fill.color = color
        if (blur > 0.5) fill.maskFilter = BlurMaskFilter((blur / 2).toFloat(), BlurMaskFilter.Blur.NORMAL)
        c.drawPath(path(p), fill)
        fill.maskFilter = null
    }
}
