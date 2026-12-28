package app.palladium.engine.layout

import app.palladium.engine.css.*
import app.palladium.engine.dom.*

/** [stretch] is `font-stretch` in percent and [variations] the `font-variation-settings` text ("" for normal): both matter only to web fonts. */
data class FontSpec(val families: List<String>, val size: Double, val weight: Int, val italic: Boolean, val smallCaps: Boolean = false, val stretch: Double = 100.0, val variations: String = "") {
    // fonts key the measurers' caches, looked up for every word and line: hash once, compare the family list last
    private val hash = (((((families.hashCode() * 31 + size.hashCode()) * 31 + weight) * 31 + italic.hashCode()) * 31 + smallCaps.hashCode()) * 31 + stretch.hashCode()) * 31 + variations.hashCode()
    override fun hashCode() = hash
    override fun equals(other: Any?) = this === other || other is FontSpec && hash == other.hash && size == other.size && weight == other.weight &&
        italic == other.italic && smallCaps == other.smallCaps && stretch == other.stretch && variations == other.variations && families == other.families
}

/**
 * Word widths and font metrics per font, for measurers whose platform calls are costly (an Android `measureText` or
 * `getFontMetrics` is a JNI call, the latter also allocates). Keyed by font, then text, so another font never gets these widths;
 * thread-safe without a lock on hits. Long texts aren't kept; a font's table is emptied when it reaches [maxPerFont].
 * [stats] counts hits, platform calls and the time spent in them (racy plain counters: diagnostics only).
 */
class MeasureCache(private val measure: (String, FontSpec) -> Double, private val metrics: (FontSpec) -> DoubleArray, private val maxPerFont: Int = 5000, private val maxFonts: Int = 256) {
    private val widths = java.util.concurrent.ConcurrentHashMap<FontSpec, java.util.concurrent.ConcurrentHashMap<String, Double>>()
    private val fontMetrics = java.util.concurrent.ConcurrentHashMap<FontSpec, DoubleArray>()
    val stats = MeasureStats()
    fun width(text: String, font: FontSpec): Double {
        if (text.length > 48) return timed(text, font)
        if (widths.size >= maxFonts && !widths.containsKey(font)) { widths.clear(); stats.evictions++ }   // fonts differ in size, weight and family: bounded too, at most maxFonts x maxPerFont words
        val m = widths.getOrPut(font) { java.util.concurrent.ConcurrentHashMap() }
        m[text]?.let { stats.hits++; return it }
        val w = timed(text, font)
        if (m.size >= maxPerFont) { m.clear(); stats.evictions++ }
        m[text] = w
        return w
    }
    private fun timed(text: String, font: FontSpec): Double {
        val a = System.nanoTime(); val w = measure(text, font)
        stats.calls++; stats.nanos += System.nanoTime() - a
        return w
    }
    /** [ascent, descent] of [font]. */
    fun metrics(font: FontSpec): DoubleArray = fontMetrics.getOrPut(font) { stats.metricCalls++; metrics.invoke(font) }
    fun clear() { widths.clear(); fontMetrics.clear() }
}

/** What a measurer's cache did; [calls] and [nanos] are platform measure calls and their total time. */
class MeasureStats {
    @JvmField var hits = 0L; @JvmField var calls = 0L; @JvmField var nanos = 0L; @JvmField var metricCalls = 0L; @JvmField var evictions = 0L
    fun snapshot() = longArrayOf(hits, calls, nanos, metricCalls, evictions)
    /** "calls/hits/time" since [before] (a [snapshot]). */
    fun since(before: LongArray): String { val c = calls - before[1]; val h = hits - before[0]
        return "$c measure calls (${(nanos - before[2]) / 1_000_000} ms), $h cache hits (${if (c + h > 0) h * 100 / (c + h) else 0}%), ${metricCalls - before[3]} font metrics, ${evictions - before[4]} cache flushes" }
}

interface TextMeasurer {
    fun width(text: String, font: FontSpec): Double
    /** The cache's counters, for diagnostics; null when the measurer keeps none. */
    val stats: MeasureStats? get() = null
    fun ascent(font: FontSpec): Double
    fun descent(font: FontSpec): Double
    fun xHeight(font: FontSpec): Double = font.size * 0.5
    /** Drop what the measurer caches (the engine asks when memory runs short). */
    fun trim() {}
    /**
     * Web fonts: make the font file [sfnt] (plain TrueType/OpenType bytes, validated by the engine) available to specs whose first family is
     * a [app.palladium.engine.font.WebFontKey] with this [id]. False: the platform cannot use it (the text then uses the next family).
     */
    fun registerFont(id: Long, sfnt: ByteArray): Boolean = false
    /** The page closed: forget font [id] (and what was cached for it). */
    fun unregisterFont(id: Long) {}
    /** True if a font family called [name] is installed (for `@font-face` `local()` and for skipping unknown names in a family list). */
    fun hasLocalFont(name: String): Boolean = false
}

/** A measurer that wants the `@font-face` rules of the style pass layout is about to measure with. */
interface StyleAware { fun styled(fontFaces: List<app.palladium.engine.css.FontFaceRule>) }

class ImageInfo(val width: Double, val height: Double, val handle: Any?)
/** The source an `<img>` shows: its absolute [url] and the [density] (image pixels per CSS pixel) it was picked for (`2x`, or `480w` over its slot). */
class ImageChoice(val url: String, val density: Double)

interface Resources {
    fun image(url: String): ImageInfo?
    /** Layout sized the image at [url], not loaded yet, as [w] x [h] (from its attributes, or 0 x 0). */
    fun imageSizeGuessed(url: String, w: Double, h: Double) {}
    /** What [img] shows (`srcset`, `sizes`, `<picture>`, `src`); by default its `src`. */
    /** The picture size of the `<video>` [e] once its player knows it, else null (a video without width and height attributes is laid out at that size). */
    fun videoSize(e: Element): Pair<Double, Double>? = null
    fun imageChoice(img: Element, baseUrl: String): ImageChoice? = img.getAttribute("src")?.trim()?.takeIf { it.isNotEmpty() }?.let { ImageChoice(UrlUtil.resolve(baseUrl, it), 1.0) }
}

object NoResources : Resources { override fun image(url: String): ImageInfo? = null }

enum class Kind { BLOCK, FLEX, GRID, TABLE, TABLE_ROW_GROUP, TABLE_ROW, TABLE_CELL, TABLE_CAPTION, TABLE_COLUMN, FLOW_ROOT, RUBY }

abstract class Box(val style: ComputedStyle, val node: Node?) {
    var parent: Box? = null
    val children = ArrayList<Box>()
    /** Border-box position relative to the parent's content-box origin, and border-box size. */
    var x = 0.0; var y = 0.0; var w = 0.0; var h = 0.0
    var mt = 0.0; var mr = 0.0; var mb = 0.0; var ml = 0.0
    var pt = 0.0; var pr = 0.0; var pb = 0.0; var pl = 0.0
    var bt = 0.0; var br = 0.0; var bb = 0.0; var bl = 0.0
    /** Relative-positioning offset applied at paint time. */
    var relX = 0.0; var relY = 0.0
    var autoML = false; var autoMR = false; var autoMT = false; var autoMB = false
    /** Static position for out-of-flow boxes, relative to the parent's content box. */
    var staticX = 0.0; var staticY = 0.0
    var containingBlock: Box? = null
    var inlineCb: InlineBox? = null
    var isFixedPos = false
    /** Extra top padding used for table-cell vertical alignment. */
    var padExtraTop = 0.0
    /** The highest [LayoutEngine.layoutBlock] sequence number finished by this box or any box below it (see there). */
    @JvmField var touchedSeq = 0
    /** Out-of-flow boxes among the descendants: 0 not looked at, 1 none, 2 some. */
    @JvmField var oofBelow = 0
    val element: Element? get() = node as? Element

    val contentW get() = (w - pl - pr - bl - br).coerceAtLeast(0.0)
    val contentH get() = (h - pt - pb - bt - bb).coerceAtLeast(0.0)
    val contentX get() = bl + pl
    val contentY get() = bt + pt
    /** Offset of the origin in which children are positioned (inline boxes are not geometric). */
    open val childOffsetX: Double get() = contentX
    open val childOffsetY: Double get() = contentY

    fun add(c: Box) { c.parent = this; children.add(c) }
    open val isInlineLevel: Boolean get() = false
    val isBlockLevel get() = !isInlineLevel
    val isOutOfFlow get() = style.position == "absolute" || style.position == "fixed"
    val isFloat get() = style.float != "none" && !isOutOfFlow
}

/** Block container / formatting context box. */
open class BlockBox(style: ComputedStyle, node: Node?, var kind: Kind = Kind.BLOCK) : Box(style, node) {
    internal val isFlowButton get() = (kind == Kind.BLOCK || kind == Kind.FLOW_ROOT) && element?.isHtml("button") == true
    internal var buttonContentOffset = 0.0
    override val childOffsetY get() = contentY + buttonContentOffset
    var inlineLevel = false
    override val isInlineLevel get() = inlineLevel
    /** True when children are all inline-level and laid out as lines. */
    var inlineContent = false
    var lines: List<LineBox> = emptyList()
    var marker: MarkerBox? = null
    /** Out-of-flow descendants whose containing block is this box (laid out after size is known). */
    val abspos = ArrayList<Box>()
    var anonymous = false
    /** What the last memoized [LayoutEngine.layoutBlock] of this box was given and left behind, and its sequence number. */
    @JvmField var memo: BlockMemo? = null
    @JvmField var memoSeq = 0
    /** Scroll extents for overflow containers (content size). */
    var scrollW = 0.0; var scrollH = 0.0
    // table data
    var tableInfo: TableInfo? = null
    var colspan = 1; var rowspan = 1
    var baselineOffset: Double? = null // first baseline relative to border-box top
    var lastBaselineOffset: Double? = null
    var collapsedL = 0.0; var collapsedR = 0.0; var collapsedT = 0.0; var collapsedB = 0.0
    var collapseOverride = false
}

class InlineBox(style: ComputedStyle, node: Node?) : Box(style, node) {
    override val isInlineLevel get() = true
    override val childOffsetX: Double get() = 0.0
    override val childOffsetY: Double get() = 0.0
    /** Set when this box is a continuation fragment (no start edge) / has no end edge. */
    var openStart = false; var openEnd = false
}

class TextBox(style: ComputedStyle, node: Node?, var text: String) : Box(style, node) {
    override val isInlineLevel get() = true
}

class BreakBox(style: ComputedStyle, node: Node?) : Box(style, node) {
    override val isInlineLevel get() = true
}

enum class ReplacedKind { IMAGE, CANVAS, VIDEO, SVG, IFRAME, INPUT, TEXTAREA, SELECT, PROGRESS, METER, OBJECT, AUDIO }

class ReplacedBox(style: ComputedStyle, node: Node?, val kind: ReplacedKind) : Box(style, node) {
    var inlineLevel = true
    override val isInlineLevel get() = inlineLevel
    var intrinsicW: Double? = null; var intrinsicH: Double? = null
    /** An `<svg>` with a viewBox but no width or height: it has an aspect ratio and no size, so with `width: auto` it fills its containing block (CSS 2.1 10.3.2). */
    var ratioOnly = false
    var image: ImageInfo? = null
    /** The address the image was asked for under (what the painter draws). */
    var imageUrl: String? = null
    var alt: String? = null
    var baselineOffset: Double? = null
}

class MarkerBox(style: ComputedStyle, val text: String?, val imageUrl: String?, val inside: Boolean, val bullet: String?) : Box(style, null) {
    override val isInlineLevel get() = true
    var markerW = 0.0; var markerH = 0.0
}

/** ::before/::after generated text, built as normal text boxes; this holds nothing extra. */

class TableInfo {
    var columns = 0
    var rows = 0
    var colWidths = DoubleArray(0)
    var rowHeights = DoubleArray(0)
    var rowY = DoubleArray(0)
    var colX = DoubleArray(0)
    val cells = ArrayList<BlockBox>()
    var captions = ArrayList<BlockBox>()
    var collapsed = false
    var spacingH = 0.0; var spacingV = 0.0
}

// ---- line layout results

abstract class Fragment { var x = 0.0; var y = 0.0; var w = 0.0; var h = 0.0 }
class TextFragment(val text: String, val box: TextBox, val style: ComputedStyle, val ascent: Double) : Fragment() { var node: Node? = null }
class InlineEdgeFragment(val box: InlineBox, val first: Boolean, val last: Boolean) : Fragment() // background / border area of an inline box on one line
class AtomicFragment(val box: Box) : Fragment()
class LineBox(val y: Double, val height: Double, val baseline: Double) {
    val fragments = ArrayList<Fragment>()
    var x = 0.0; var width = 0.0
}

/** The inputs of a block layout and the geometry it left on the box itself: the same inputs and the same geometry later mean the same result. */
class BlockMemo(val cbW: Double, val fixedW: Long, val fixedH: Long, val shrink: Boolean, private val geo: DoubleArray, /** The border-box height of the layout with no forced height (NaN if this one had one): what a box whose forced height only sets its own height goes back to. */ val naturalH: Double) {
    fun sameGeometry(b: BlockBox): Boolean {
        val g = geo
        return g[0] == b.w && g[1] == b.h && g[2] == b.mt && g[3] == b.mr && g[4] == b.mb && g[5] == b.ml && g[6] == b.pt && g[7] == b.pr && g[8] == b.pb && g[9] == b.pl &&
            g[10] == b.bt && g[11] == b.br && g[12] == b.bb && g[13] == b.bl && g[14] == b.relX && g[15] == b.relY && g[16] == b.padExtraTop && g[17] == b.scrollW && g[18] == b.scrollH &&
            g[19] == (if (b.autoML) 1.0 else 0.0) + (if (b.autoMR) 2.0 else 0.0) + (if (b.autoMT) 4.0 else 0.0) + (if (b.autoMB) 8.0 else 0.0) &&
            g[20].toRawBits() == (b.baselineOffset ?: Double.NaN).toRawBits() && g[21].toRawBits() == (b.lastBaselineOffset ?: Double.NaN).toRawBits() &&
            g[22] == b.buttonContentOffset
    }
    companion object {
        fun bits(d: Double?) = if (d == null) 0x7ff8dead00000000L else d.toRawBits()
        fun of(b: BlockBox, cbW: Double, fixedW: Double?, fixedH: Double?, shrink: Boolean, naturalH: Double = if (fixedH == null) b.h else Double.NaN) = BlockMemo(cbW, bits(fixedW), bits(fixedH), shrink, doubleArrayOf(
            b.w, b.h, b.mt, b.mr, b.mb, b.ml, b.pt, b.pr, b.pb, b.pl, b.bt, b.br, b.bb, b.bl, b.relX, b.relY, b.padExtraTop, b.scrollW, b.scrollH,
            (if (b.autoML) 1.0 else 0.0) + (if (b.autoMR) 2.0 else 0.0) + (if (b.autoMT) 4.0 else 0.0) + (if (b.autoMB) 8.0 else 0.0), b.baselineOffset ?: Double.NaN, b.lastBaselineOffset ?: Double.NaN,
            b.buttonContentOffset), naturalH)
    }
}
