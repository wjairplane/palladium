package app.palladium.desktop

import app.palladium.engine.css.Color
import app.palladium.engine.layout.*
import app.palladium.engine.paint.*
import java.awt.*
import java.awt.geom.*
import java.awt.image.BufferedImage
import java.awt.image.ConvolveOp
import java.awt.image.Kernel
import java.util.concurrent.ConcurrentHashMap
import app.palladium.engine.font.WebFontKey
import kotlin.math.*

object AwtFonts {
    private val cache = ConcurrentHashMap<FontSpec, Font>()
    private val available: Set<String> by lazy { GraphicsEnvironment.getLocalGraphicsEnvironment().availableFontFamilyNames.map { it.lowercase() }.toSet() }
    /** Web fonts by the id the engine registered them under ([WebFontKey]); the JDK keeps its own copy of the bytes. */
    private val web = ConcurrentHashMap<Long, Font>()
    fun registerWeb(id: Long, sfnt: ByteArray): Boolean = try { web[id] = Font.createFont(Font.TRUETYPE_FONT, java.io.ByteArrayInputStream(sfnt)); true } catch (e: Exception) { false }
    fun unregisterWeb(id: Long) { web.remove(id); cache.keys.removeIf { f -> f.families.firstOrNull()?.let { WebFontKey.parse(it)?.id == id } == true } }
    private fun mapFamily(l: String, n: String): String? = when (l) { "serif", "times", "times new roman", "georgia" -> "Serif"; "sans-serif", "system-ui", "-apple-system", "blinkmacsystemfont", "arial", "helvetica", "roboto", "segoe ui", "ui-sans-serif" -> "SansSerif"; "monospace", "courier", "courier new", "ui-monospace", "menlo", "consolas", "monaco" -> "Monospaced"; else -> if (l in available) n else null }
    fun isWeb(f: FontSpec) = f.families.firstOrNull()?.let { WebFontKey.isKey(it) } == true
    fun hasLocal(name: String) = mapFamily(name.lowercase(), name) != null
    /** Variable fonts draw at their default instance here (java.awt has no variation axes); synthetic bold and italic come from the style flags. */
    private fun webFont(k: WebFontKey, size: Double): Font? {
        val base = web[k.id] ?: return null
        val wght = k.axes.firstOrNull { it.first == "wght" }?.second ?: 400.0
        val style = (if (k.fakeBold || wght >= 600) Font.BOLD else 0) or (if (k.fakeItalic) Font.ITALIC else 0)
        // kerning on, as browsers have it
        return base.deriveFont(mapOf(java.awt.font.TextAttribute.SIZE to size.toFloat(), java.awt.font.TextAttribute.KERNING to java.awt.font.TextAttribute.KERNING_ON)).deriveFont(style)
    }
    fun font(f: FontSpec): Font = cache.getOrPut(f) {
        f.families.firstOrNull()?.let { WebFontKey.parse(it) }?.let { k -> webFont(k, f.size)?.let { return@getOrPut it } }
        var family = "SansSerif"
        for (n in f.families) {
            val l = n.lowercase()
            val mapped = mapFamily(l, n)
            if (mapped != null) { family = mapped; break }
        }
        val style = (if (f.weight >= 600) Font.BOLD else 0) or (if (f.italic) Font.ITALIC else 0)
        Font(family, style, 12).deriveFont(f.size.toFloat())
    }
}

object AwtMeasurer : TextMeasurer {
    private val img = BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB)
    private val g = img.createGraphics().also { it.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON); it.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON) }
    /** PALLADIUM_MEASURE_US=n: every platform measure call also spins n microseconds, roughly a phone's JNI `Paint` call, so call counts show as time. */
    private val slowNs = (System.getenv("PALLADIUM_MEASURE_US")?.toLongOrNull() ?: 0L) * 1000
    private fun spin() { if (slowNs > 0) { val end = System.nanoTime() + slowNs; while (System.nanoTime() < end) Thread.onSpinWait() } }
    // web fonts are measured at 8x size and scaled down: at small sizes the JDK's hinting rounds each advance to whole pixels, which no browser's layout does
    private val cache = MeasureCache({ text, font -> spin(); synchronized(this) { val f = AwtFonts.font(font); if (AwtFonts.isWeb(font)) g.getFontMetrics(f.deriveFont(f.size2D * 8)).getStringBounds(text, g).width / 8 else g.getFontMetrics(f).getStringBounds(text, g).width } },
        { font -> spin(); synchronized(this) { val m = g.getFontMetrics(AwtFonts.font(font)); doubleArrayOf(min(m.ascent.toDouble(), font.size * 0.95), min(m.descent.toDouble(), font.size * 0.3)) } })
    override val stats get() = cache.stats
    override fun width(text: String, font: FontSpec): Double = cache.width(text, font)
    override fun ascent(font: FontSpec) = cache.metrics(font)[0]
    override fun descent(font: FontSpec) = cache.metrics(font)[1]
    override fun registerFont(id: Long, sfnt: ByteArray) = AwtFonts.registerWeb(id, sfnt)
    override fun unregisterFont(id: Long) = AwtFonts.unregisterWeb(id)
    override fun hasLocalFont(name: String) = AwtFonts.hasLocal(name)
}

class AwtGfx(private var g: Graphics2D, private val w: Int, private val h: Int) : Gfx {
    private class Layer(val img: BufferedImage, val g: Graphics2D, val prev: Graphics2D, val alpha: Double, val cm: FloatArray?, val blur: Double)
    private val stack = ArrayList<Any>()  // Graphics2D snapshot or Layer

    init { setup(g) }
    private fun setup(g: Graphics2D) {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON)
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
    }
    private fun col(c: Int) = java.awt.Color(Color.red(c), Color.green(c), Color.blue(c), Color.alpha(c))

    override fun save() { stack.add(g); g = g.create() as Graphics2D }
    override fun restore() {
        if (stack.isEmpty()) return
        val top = stack.removeAt(stack.size - 1)
        if (top is Layer) {
            g.dispose()
            var img = top.img
            top.cm?.let { applyMatrix(img, it) }
            if (top.blur > 0) img = blur(img, top.blur)
            g = top.prev
            val t = g.transform; val clip = g.clip
            g.transform = AffineTransform()
            g.clip = null
            val c = g.composite
            g.composite = AlphaComposite.getInstance(AlphaComposite.SRC_OVER, top.alpha.toFloat().coerceIn(0f, 1f))
            g.drawImage(img, 0, 0, null)
            g.composite = c; g.transform = t; g.clip = clip
        } else { g.dispose(); g = top as Graphics2D }
    }
    override fun saveLayer(alpha: Double, colorMatrix: FloatArray?, blur: Double) {
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        val lg = img.createGraphics(); setup(lg)
        lg.transform = g.transform; lg.clip = g.clip
        stack.add(Layer(img, lg, g, alpha, colorMatrix, blur))
        g = lg
    }
    private class MaskLayer(val img: BufferedImage, val prev: Graphics2D)
    private val maskStack = ArrayList<MaskLayer>()
    override fun setMaskMode(on: Boolean) {
        if (on) {
            val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
            val mg = img.createGraphics(); setup(mg); mg.transform = g.transform; mg.clip = g.clip
            maskStack.add(MaskLayer(img, g)); g = mg
        } else {
            val m = maskStack.removeLastOrNull() ?: return
            g.dispose(); g = m.prev
            val t = g.transform; val clip = g.clip; val c = g.composite
            g.transform = AffineTransform(); g.clip = null
            g.composite = AlphaComposite.DstIn
            g.drawImage(m.img, 0, 0, null)
            g.composite = c; g.transform = t; g.clip = clip
        }
    }
    override fun translate(dx: Double, dy: Double) = g.translate(dx, dy)
    override fun concat(a: Double, b: Double, c: Double, d: Double, e: Double, f: Double) = g.transform(AffineTransform(a, b, c, d, e, f))
    override fun clipRect(x: Double, y: Double, w: Double, h: Double) = g.clip(Rectangle2D.Double(x, y, w, h))
    override fun clipPath(p: PathData) = g.clip(shape(p))
    override fun fillRect(x: Double, y: Double, w: Double, h: Double, color: Int) { g.color = col(color); g.fill(Rectangle2D.Double(x, y, w, h)) }

    private fun shape(p: PathData): Path2D.Double {
        val s = Path2D.Double(if (p.evenOdd) Path2D.WIND_EVEN_ODD else Path2D.WIND_NON_ZERO)
        var open = false
        for (o in p.ops) when (o) {
            is PathData.Op.Move -> { s.moveTo(o.x, o.y); open = true }
            is PathData.Op.Line -> if (open) s.lineTo(o.x, o.y) else { s.moveTo(o.x, o.y); open = true }
            is PathData.Op.Quad -> if (open) s.quadTo(o.x1, o.y1, o.x, o.y)
            is PathData.Op.Cubic -> if (open) s.curveTo(o.x1, o.y1, o.x2, o.y2, o.x, o.y)
            PathData.Op.Close -> if (open) s.closePath()
        }
        return s
    }

    private fun fractions(o: DoubleArray, c: IntArray): Pair<FloatArray, Array<java.awt.Color>> {
        val fs = ArrayList<Float>(); val cs = ArrayList<java.awt.Color>()
        var last = -1f
        for (i in o.indices) {
            var f = o[i].toFloat().coerceIn(0f, 1f)
            if (f <= last) f = last + 0.00001f
            if (f > 1f) { if (fs.isNotEmpty()) cs[cs.size - 1] = col(c[i]); continue }
            fs.add(f); cs.add(col(c[i])); last = f
        }
        if (fs.size < 2) { fs.clear(); cs.clear(); fs.add(0f); fs.add(1f); val cc = col(c.firstOrNull() ?: 0); cs.add(cc); cs.add(cc) }
        return fs.toFloatArray() to cs.toTypedArray()
    }

    private fun awtPaint(p: app.palladium.engine.paint.Paint): java.awt.Paint? = when (p) {
        is app.palladium.engine.paint.Paint.Solid -> col(p.color)
        is app.palladium.engine.paint.Paint.Linear -> {
            val (f, c) = fractions(p.offsets, p.colors)
            if (p.x0 == p.x1 && p.y0 == p.y1) c.last() else LinearGradientPaint(Point2D.Double(p.x0, p.y0), Point2D.Double(p.x1, p.y1), f, c, if (p.repeat) MultipleGradientPaint.CycleMethod.REPEAT else MultipleGradientPaint.CycleMethod.NO_CYCLE)
        }
        is app.palladium.engine.paint.Paint.Radial -> {
            val (f, c) = fractions(p.offsets, p.colors)
            val t = AffineTransform(); t.translate(p.cx, p.cy); t.scale(1.0, p.ry / p.rx); t.translate(-p.cx, -p.cy)
            RadialGradientPaint(Point2D.Double(p.cx, p.cy), p.rx.toFloat(), Point2D.Double(p.cx, p.cy), f, c, if (p.repeat) MultipleGradientPaint.CycleMethod.REPEAT else MultipleGradientPaint.CycleMethod.NO_CYCLE, MultipleGradientPaint.ColorSpaceType.SRGB, t)
        }
        is app.palladium.engine.paint.Paint.Conic -> null
        is app.palladium.engine.paint.Paint.Pattern -> null
    }

    override fun fillPath(p: PathData, paint: app.palladium.engine.paint.Paint) {
        if (paint is app.palladium.engine.paint.Paint.Conic) { fillConic(p, paint); return }
        val ap = awtPaint(paint) ?: return
        g.paint = ap; g.fill(shape(p))
    }
    private fun fillConic(p: PathData, c: app.palladium.engine.paint.Paint.Conic) {
        val s = shape(p); val b = s.bounds2D
        val save = g.clip; g.clip(s)
        val r = hypot(b.width, b.height) + 2
        val steps = 180
        for (i in 0 until steps) {
            val t0 = i.toDouble() / steps; val t1 = (i + 1).toDouble() / steps
            val a0 = Math.toRadians(c.startDeg + t0 * 360 - 90); val a1 = Math.toRadians(c.startDeg + t1 * 360 - 90)
            val wedge = Path2D.Double(); wedge.moveTo(c.cx, c.cy); wedge.lineTo(c.cx + r * cos(a0), c.cy + r * sin(a0)); wedge.lineTo(c.cx + r * cos(a1 + 0.01), c.cy + r * sin(a1 + 0.01)); wedge.closePath()
            g.color = col(colorAt(c.offsets, c.colors, (t0 + t1) / 2)); g.fill(wedge)
        }
        g.clip = save
    }
    private fun colorAt(o: DoubleArray, cs: IntArray, t: Double): Int {
        if (t <= o.first()) return cs.first()
        if (t >= o.last()) return cs.last()
        for (i in 1 until o.size) {
            if (t > o[i]) continue
            val k = if (o[i] == o[i - 1]) 1.0 else (t - o[i - 1]) / (o[i] - o[i - 1])
            val c0 = cs[i - 1]; val c1 = cs[i]
            fun mix(x: Int, y: Int): Int = (x + (y - x) * k).roundToInt()
            return Color.argb(mix(Color.alpha(c0), Color.alpha(c1)), mix(Color.red(c0), Color.red(c1)), mix(Color.green(c0), Color.green(c1)), mix(Color.blue(c0), Color.blue(c1)))
        }
        return cs.last()
    }

    override fun strokePath(p: PathData, paint: app.palladium.engine.paint.Paint, stroke: app.palladium.engine.paint.Stroke) {
        val ap = awtPaint(paint) ?: return
        val cap = when (stroke.cap) { "round" -> BasicStroke.CAP_ROUND; "square" -> BasicStroke.CAP_SQUARE; else -> BasicStroke.CAP_BUTT }
        val join = when (stroke.join) { "round" -> BasicStroke.JOIN_ROUND; "bevel" -> BasicStroke.JOIN_BEVEL; else -> BasicStroke.JOIN_MITER }
        val dashes = stroke.dashes?.map { max(0.01f, it.toFloat()) }?.toFloatArray()
        g.stroke = BasicStroke(stroke.width.toFloat(), cap, join, max(1f, stroke.miter.toFloat()), dashes, stroke.dashOffset.toFloat())
        g.paint = ap; g.draw(shape(p))
    }

    override fun drawText(text: String, x: Double, baselineY: Double, font: FontSpec, color: Int, letterSpacing: Double) {
        g.font = AwtFonts.font(font); g.color = col(color)
        if (letterSpacing == 0.0) g.drawString(text, x.toFloat(), baselineY.toFloat())
        else { var cx = x; for (ch in text) { val s = ch.toString(); g.drawString(s, cx.toFloat(), baselineY.toFloat()); cx += AwtMeasurer.width(s, font) + letterSpacing } }
    }

    override fun drawImage(image: Any, sx: Double, sy: Double, sw: Double, sh: Double, dx: Double, dy: Double, dw: Double, dh: Double, smooth: Boolean) {
        val img = image as? BufferedImage ?: return
        val t = AffineTransform(); t.translate(dx, dy); t.scale(dw / sw, dh / sh); t.translate(-sx, -sy)
        g.drawImage(img, t, null)
    }
    override fun imageSize(image: Any): Pair<Double, Double>? = (image as? BufferedImage)?.let { it.width.toDouble() to it.height.toDouble() }

    override fun drawShadow(p: PathData, color: Int, blur: Double) {
        if (blur <= 0.5) { g.color = col(color); g.fill(shape(p)); return }
        // approximate gaussian by layered translucent fills
        val s = shape(p)
        val steps = min(8, max(3, (blur / 2).toInt()))
        val a = Color.alpha(color) / 255.0
        for (i in steps downTo 1) {
            val grow = blur * i / steps / 2
            g.color = col(Color.withAlpha(color, (1.0 / steps) * 1.2).let { Color.argb((Color.alpha(color) / steps.toDouble() * 1.2).toInt().coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color)) })
            g.stroke = BasicStroke((grow * 2).toFloat(), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            g.draw(s)
        }
        g.color = col(color); g.fill(s)
    }

    private fun applyMatrix(img: BufferedImage, m: FloatArray) {
        for (y in 0 until img.height) for (x in 0 until img.width) {
            val p = img.getRGB(x, y)
            val a = (p ushr 24) and 255; if (a == 0) continue
            val r = (p shr 16) and 255; val gg = (p shr 8) and 255; val b = p and 255
            fun ch(i: Int) = (m[i * 5] * r + m[i * 5 + 1] * gg + m[i * 5 + 2] * b + m[i * 5 + 3] * a + m[i * 5 + 4]).roundToInt().coerceIn(0, 255)
            img.setRGB(x, y, (ch(3) shl 24) or (ch(0) shl 16) or (ch(1) shl 8) or ch(2))
        }
    }
    private fun blur(img: BufferedImage, r: Double): BufferedImage {
        val n = (r.roundToInt() * 2 + 1).coerceIn(3, 25)
        val k = FloatArray(n) { 1f / n }
        val h = ConvolveOp(Kernel(n, 1, k), ConvolveOp.EDGE_NO_OP, null).filter(img, null)
        return ConvolveOp(Kernel(1, n, k), ConvolveOp.EDGE_NO_OP, null).filter(h, null)
    }
}
