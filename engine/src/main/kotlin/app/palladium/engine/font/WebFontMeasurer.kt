package app.palladium.engine.font

import app.palladium.engine.css.FontFaceRule
import app.palladium.engine.layout.*
import app.palladium.engine.paint.Gfx

/**
 * The page's text measurer: the platform's, with web fonts. A text run is split by the font that draws each character
 * ([Resolved.split]) and each piece measured by the platform with a spec naming the registered font ([WebFontKey]); pages (and
 * families) without web fonts go straight to the platform. Layout learns the page's `@font-face` rules through [styled].
 */
class WebFontMeasurer(private val inner: TextMeasurer, val set: WebFontSet) : TextMeasurer, StyleAware {
    override val stats: MeasureStats? get() = inner.stats
    override fun styled(fontFaces: List<FontFaceRule>) { set.update(fontFaces) }

    override fun width(text: String, font: FontSpec): Double {
        if (!set.active) return inner.width(text, font)
        val r = set.resolve(font) ?: return inner.width(text, font)
        r.uniform(text)?.let { return inner.width(text, it) }
        val segs = r.split(text)
        var w = 0.0
        for (s in segs) w += inner.width(s.text, s.spec)
        return w
    }
    override fun ascent(font: FontSpec): Double = inner.ascent(primarySpec(font))
    override fun descent(font: FontSpec): Double = inner.descent(primarySpec(font))
    override fun xHeight(font: FontSpec): Double = inner.xHeight(primarySpec(font))
    override fun trim() { inner.trim() }
    override fun registerFont(id: Long, sfnt: ByteArray) = inner.registerFont(id, sfnt)
    override fun unregisterFont(id: Long) = inner.unregisterFont(id)
    override fun hasLocalFont(name: String) = inner.hasLocalFont(name)

    private fun primarySpec(font: FontSpec): FontSpec {
        if (!set.active) return font
        val r = set.resolve(font) ?: return font
        return r.primarySpec()
    }
}

/** Draws text runs piece by piece, each with the font that has its characters (see [WebFontMeasurer]); everything else passes through. */
class FontRunGfx(private val g: Gfx, private val set: WebFontSet, private val measurer: TextMeasurer) : Gfx by g {
    override fun drawText(text: String, x: Double, baselineY: Double, font: FontSpec, color: Int, letterSpacing: Double) {
        val r = if (set.active) set.resolve(font) else null
        if (r == null) { g.drawText(text, x, baselineY, font, color, letterSpacing); return }
        r.uniform(text)?.let { g.drawText(text, x, baselineY, it, color, letterSpacing); return }
        var cx = x
        val segs = r.split(text)
        for ((i, s) in segs.withIndex()) {
            g.drawText(s.text, cx, baselineY, s.spec, color, letterSpacing)
            if (i < segs.size - 1) cx += measurer.width(s.text, s.spec) + letterSpacing * s.text.length   // the advance is for the next piece only
        }
    }
}
