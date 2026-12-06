package app.palladium.browser

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.animation.ValueAnimator

/** Every colour of the browser chrome, in one place: [light], [dark] (system dark mode) and [privateTab] (always dark, lavender accents). */
class Palette(
    /** Browsing chrome and the new tab page. */
    val bg: Int,
    /** Background of the full-screen lists (tabs, settings, downloads). */
    val bg2: Int,
    /** Cards on [bg2]. */
    val card: Int,
    /** Address bar and search box. */
    val pill: Int,
    val ink: Int, val icon: Int, val muted: Int, val faint: Int, val divider: Int,
    /** Buttons and the progress line, and text that sits on [bg] in the accent colour. */
    val blue: Int, val onBlue: Int, val accentText: Int,
    val track: Int, val segTrack: Int, val segSel: Int, val thumbBg: Int,
    val switchOffFill: Int, val switchOffLine: Int, val switchOnThumb: Int,
    val handle: Int, val scrim: Int,
    /** The tab-count button's colour. */
    val count: Int,
    val night: Boolean,
    val private: Boolean,
)

object Colors {
    val light = Palette(
        bg = 0xFFFFFFFF.toInt(), bg2 = 0xFFF0F4F9.toInt(), card = 0xFFFFFFFF.toInt(), pill = 0xFFF0F4F9.toInt(),
        ink = 0xFF1F1F1F.toInt(), icon = 0xFF444746.toInt(), muted = 0xFF5E5E5E.toInt(), faint = 0xFF747775.toInt(), divider = 0xFFEEF0F2.toInt(),
        blue = 0xFF0B57D0.toInt(), onBlue = Color.WHITE, accentText = 0xFF0B57D0.toInt(),
        track = 0xFFE3E3E3.toInt(), segTrack = 0xFFDDE3EA.toInt(), segSel = Color.WHITE, thumbBg = 0xFFFAFAFA.toInt(),
        switchOffFill = 0xFFE1E3E1.toInt(), switchOffLine = 0xFF747775.toInt(), switchOnThumb = Color.WHITE,
        handle = 0xFFC4C7C5.toInt(), scrim = 0x66000000, count = 0xFF444746.toInt(), night = false, private = false)
    val dark = Palette(
        bg = 0xFF121316.toInt(), bg2 = 0xFF121316.toInt(), card = 0xFF1F2026.toInt(), pill = 0xFF2C2D36.toInt(),
        ink = 0xFFE8E8EC.toInt(), icon = 0xFFC4C7C5.toInt(), muted = 0xFFA9A9B5.toInt(), faint = 0xFF8E918F.toInt(), divider = 0xFF2C2D36.toInt(),
        blue = 0xFFA8C7FA.toInt(), onBlue = 0xFF062E6F.toInt(), accentText = 0xFFA8C7FA.toInt(),
        track = 0xFF2C2D36.toInt(), segTrack = 0xFF2C2D36.toInt(), segSel = 0xFF4A4C58.toInt(), thumbBg = 0xFF18191D.toInt(),
        switchOffFill = 0xFF2C2D36.toInt(), switchOffLine = 0xFF8E918F.toInt(), switchOnThumb = 0xFF062E6F.toInt(),
        handle = 0xFF5A5C66.toInt(), scrim = 0x99000000.toInt(), count = 0xFFC4C7C5.toInt(), night = true, private = false)
    val privateTab = Palette(
        bg = 0xFF1B1C22.toInt(), bg2 = 0xFF1B1C22.toInt(), card = 0xFF2C2D36.toInt(), pill = 0xFF2C2D36.toInt(),
        ink = 0xFFE8E8EC.toInt(), icon = 0xFFC9C9D1.toInt(), muted = 0xFFBDBDC7.toInt(), faint = 0xFF9A9AA6.toInt(), divider = 0xFF363742.toInt(),
        blue = 0xFFC7C2F0.toInt(), onBlue = 0xFF2E2A4A.toInt(), accentText = 0xFFC7C2F0.toInt(),
        track = 0xFF2C2D36.toInt(), segTrack = 0xFF2C2D36.toInt(), segSel = 0xFF4A4760.toInt(), thumbBg = 0xFF22232A.toInt(),
        switchOffFill = 0xFF2C2D36.toInt(), switchOffLine = 0xFF9A9AA6.toInt(), switchOnThumb = 0xFF2E2A4A.toInt(),
        handle = 0xFF5A5C66.toInt(), scrim = 0x99000000.toInt(), count = 0xFFC7C2F0.toInt(), night = true, private = true)

    fun isNight(c: Context) = (c.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    /** The palette for [c]'s current system mode; [private] tabs always get the private look. */
    fun of(c: Context, private: Boolean = false): Palette = if (private) privateTab else if (isNight(c)) dark else light
}

/** Inter (OFL), one variable font in the assets with the weights 400-700; no downloadable fonts. */
object Inter {
    private val cache = HashMap<Int, Typeface>()
    @Synchronized fun get(c: Context, weight: Int): Typeface = cache.getOrPut(weight) {
        try { Typeface.Builder(c.applicationContext.assets, "fonts/InterVariable.ttf").setFontVariationSettings("'wght' $weight").setWeight(weight).build() ?: fallback(weight) }
        catch (e: Throwable) { fallback(weight) }
    }
    private fun fallback(w: Int) = Typeface.create(Typeface.DEFAULT, w, false)
}

/** Small view-building helpers: sizes in dp, Inter text, rounded backgrounds, ripples, icon buttons. */
class Ui(val ctx: Context) {
    val density = ctx.resources.displayMetrics.density
    fun dp(v: Number) = (v.toFloat() * density).toInt()
    fun dpf(v: Number) = v.toFloat() * density

    fun text(s: CharSequence, sizeSp: Float, weight: Int, color: Int): TextView = TextView(ctx).apply {
        text = s; setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp); typeface = Inter.get(ctx, weight); setTextColor(color)
        includeFontPadding = false
    }

    fun round(color: Int, radiusDp: Float, strokeDp: Float = 0f, strokeColor: Int = 0) = GradientDrawable().apply {
        setColor(color); cornerRadius = dpf(radiusDp); if (strokeDp > 0) setStroke(dp(strokeDp), strokeColor)
    }
    fun roundTop(color: Int, radiusDp: Float) = GradientDrawable().apply { setColor(color); val r = dpf(radiusDp); cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f) }
    fun oval(color: Int) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }

    /** A drawable with a press ripple over [base]; [rippleColor] is the colour of the ripple. */
    fun ripple(base: android.graphics.drawable.Drawable?, rippleColor: Int, radiusDp: Float = 0f, oval: Boolean = false): RippleDrawable {
        val mask = GradientDrawable().apply { setColor(Color.BLACK); if (oval) shape = GradientDrawable.OVAL else cornerRadius = dpf(radiusDp) }
        return RippleDrawable(ColorStateList.valueOf(rippleColor), base, mask)
    }
    fun rippleColor(p: Palette) = if (p.night) 0x33FFFFFF else 0x1F000000

    /** A [sizeDp] icon centred in a [boxW] x [boxH] dp touch area. */
    fun iconBtn(res: Int, desc: String, tint: Int, p: Palette, sizeDp: Int = 22, boxW: Int = 44, boxH: Int = 44): ImageView = ImageView(ctx).apply {
        setImageResource(res); setColorFilter(tint); contentDescription = desc
        scaleType = ImageView.ScaleType.FIT_CENTER
        val ph = dp((boxW - sizeDp) / 2f); val pv = dp((boxH - sizeDp) / 2f)
        setPadding(ph, pv, ph, pv)
        background = ripple(null, rippleColor(p), oval = true)
        layoutParams = LinearLayout.LayoutParams(dp(boxW), dp(boxH))
    }

    fun icon(res: Int, sizeDp: Int, tint: Int): ImageView = ImageView(ctx).apply {
        setImageResource(res); setColorFilter(tint); layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    }

    fun hspace(w: Int) = View(ctx).apply { layoutParams = LinearLayout.LayoutParams(dp(w), 1) }
    fun vspace(h: Int) = View(ctx).apply { layoutParams = LinearLayout.LayoutParams(1, dp(h)) }
    fun divider(color: Int, vMarginDp: Int = 0) = View(ctx).apply { setBackgroundColor(color); layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply { topMargin = dp(vMarginDp); bottomMargin = dp(vMarginDp) } }
}

/** The tab-count button: a 20 dp rounded square with the number inside, in a 44 dp touch area. */
class CountButton(c: Context) : View(c) {
    var count = 1; set(v) { field = v; contentDescription = "$v tabs"; invalidate() }
    var color = 0xFF444746.toInt(); set(v) { field = v; invalidate() }
    private val d = c.resources.displayMetrics.density
    private val box = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2 * d }
    private val num = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; textSize = 12 * d; typeface = Inter.get(c, 700) }
    private val r = RectF()
    init { contentDescription = "1 tab" }
    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f; val cy = height / 2f; val h = 10 * d
        box.color = color; num.color = color
        r.set(cx - h + d, cy - h + d, cx + h - d, cy + h - d)
        canvas.drawRoundRect(r, 5 * d, 5 * d, box)
        val t = if (count > 99) ":)" else count.toString()
        canvas.drawText(t, cx, cy - (num.ascent() + num.descent()) / 2f, num)
    }
}

/** A Material-style switch drawn as in the design: 44 x 26 dp, blue track with a big white thumb when on, outlined grey with a small thumb when off. */
class SwitchView(c: Context, private var p: Palette) : View(c) {
    var checked = false; private set
    private var f = 0f
    private val d = c.resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val r = RectF()
    private var anim: ValueAnimator? = null
    fun setPalette(np: Palette) { p = np; invalidate() }
    fun set(on: Boolean, animate: Boolean = true) {
        if (on == checked && (f == (if (on) 1f else 0f))) return
        checked = on
        anim?.cancel()
        if (!animate) { f = if (on) 1f else 0f; invalidate(); return }
        anim = ValueAnimator.ofFloat(f, if (on) 1f else 0f).apply { duration = 160; addUpdateListener { f = it.animatedValue as Float; invalidate() }; start() }
    }
    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension((44 * d).toInt(), (26 * d).toInt())
    private fun mix(a: Int, b: Int, t: Float): Int {
        fun ch(s: Int) = ((a shr s and 255) + ((b shr s and 255) - (a shr s and 255)) * t).toInt()
        return (ch(24) shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }
    override fun onDraw(canvas: Canvas) {
        val w = 44 * d; val h = 26 * d
        val lineW = 2 * d * (1 - f)
        // track
        paint.style = Paint.Style.FILL; paint.color = mix(p.switchOffFill, p.blue, f)
        r.set(0f, 0f, w, h); canvas.drawRoundRect(r, h / 2, h / 2, paint)
        if (lineW > 0.2f) {
            paint.style = Paint.Style.STROKE; paint.strokeWidth = lineW; paint.color = p.switchOffLine
            r.set(lineW / 2, lineW / 2, w - lineW / 2, h - lineW / 2); canvas.drawRoundRect(r, h / 2, h / 2, paint)
        }
        // thumb: 12 dp at x 4..16 (off) -> 20 dp at x 21..41 (on); the centre moves 10 -> 31 dp
        val rad = (6 + 4 * f) * d
        val cx = (10 + 21 * f) * d
        paint.style = Paint.Style.FILL; paint.color = mix(p.switchOffLine, p.switchOnThumb, f)
        canvas.drawCircle(cx, h / 2, rad, paint)
    }
}

/** The Palladium logo of the new tab page: a blue rounded square with the cell's number and "Pd". */
class LogoView(c: Context, private val blue: Int = 0xFF0B57D0.toInt()) : View(c) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val r = RectF()
    private val small = Inter.get(c, 600); private val big = Inter.get(c, 700)
    init { contentDescription = "Palladium logo" }
    override fun onDraw(canvas: Canvas) {
        val s = width / 108f
        paint.color = blue; r.set(0f, 0f, width.toFloat(), height.toFloat()); canvas.drawRoundRect(r, 26 * s, 26 * s, paint)
        txt.typeface = small; txt.textSize = 17 * s; txt.textAlign = Paint.Align.LEFT; txt.alpha = 217
        canvas.drawText("46", 16 * s, 30 * s, txt)
        txt.typeface = big; txt.textSize = 50 * s; txt.textAlign = Paint.Align.CENTER; txt.alpha = 255; txt.letterSpacing = -0.02f
        canvas.drawText("Pd", 54 * s, 80 * s, txt)
    }
}

/** The thin loading line under the address bar: always 3 dp tall (so the page never jumps), drawn only while loading. */
class ProgressLine(c: Context) : View(c) {
    var progress = 0; set(v) { field = v; invalidate() }
    var active = false; set(v) { if (field != v) { field = v; invalidate() } }
    var trackColor = 0xFFE3E3E3.toInt(); var fillColor = 0xFF0B57D0.toInt()
    private val paint = Paint()
    override fun onDraw(canvas: Canvas) {
        if (!active) return
        paint.color = trackColor; canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
        paint.color = fillColor; canvas.drawRect(0f, 0f, width * progress.coerceIn(0, 100) / 100f, height.toFloat(), paint)
    }
}

/** A column that is at most [maxFraction] of the available height tall (the sheet's content scrolls beyond that). */
class CappedColumn(c: Context, private val maxFraction: Float) : LinearLayout(c) {
    override fun onMeasure(w: Int, h: Int) {
        val cap = (MeasureSpec.getSize(h) * maxFraction).toInt()
        super.onMeasure(w, MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST))
    }
}
