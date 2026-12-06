package app.palladium.engine.css

import kotlin.math.*

class GradientStop(val color: Int, val pos: Len?)
class Gradient(val kind: String, val repeating: Boolean, val angleDeg: Double, val toCorner: String?, val shape: String, val sizeKw: String, val cx: Len, val cy: Len, val stops: List<GradientStop>, val rx: Len? = null, val ry: Len? = null)

sealed class BgImage {
    class Url(val url: String) : BgImage()
    class Grad(val g: Gradient) : BgImage()
}
class BgLayer(val image: BgImage?, val posX: Len, val posY: Len, val sizeMode: String, val sizeW: Len, val sizeH: Len, val repeatX: String, val repeatY: String, val attachment: String, val origin: String, val clip: String)
class Shadow(val x: Double, val y: Double, val blur: Double, val spread: Double, val color: Int, val inset: Boolean)
class TransformFn(val name: String, val args: List<Len>, val angles: List<Double>)
class TimingFn(val kind: String, val a: Double = 0.0, val b: Double = 0.0, val c: Double = 0.0, val d: Double = 0.0, val steps: Int = 1, val jumpStart: Boolean = false)
class Transition(val prop: String, val duration: Double, val timing: TimingFn, val delay: Double)
class AnimationSpec(val name: String, val duration: Double, val timing: TimingFn, val delay: Double, val iterations: Double, val direction: String, val fill: String, val paused: Boolean)

sealed class Track {
    data class Fixed(val len: Len) : Track()
    data class Fr(val fr: Double) : Track()
    data class Kw(val name: String) : Track()                       // auto, min-content, max-content
    data class MinMax(val min: Track, val max: Track) : Track()
    data class FitContent(val len: Len) : Track()
    data class Repeat(val count: Int, val kind: String, val tracks: List<Track>, val names: List<List<String>>) : Track() // kind: n | auto-fill | auto-fit
}
class GridTemplate(val tracks: List<Track>, val lineNames: List<List<String>>)

class FontFamilies(val names: List<String>)

class Edge(val top: Len, val right: Len, val bottom: Len, val left: Len)

class ComputedStyle {
    companion object { private var uids = 0 }
    /** Identifies this object in style-sharing keys (a plain counter: a rare duplicate only costs a hash collision). */
    @JvmField val uid = ++uids
    var display = "inline"; var position = "static"; var float = "none"; var clear = "none"; var visibility = "visible"
    var overflowX = "visible"; var overflowY = "visible"; var boxSizing = "content-box"
    var width: Len = Len.Auto; var height: Len = Len.Auto
    var minWidth: Len = Len.Auto; var minHeight: Len = Len.Auto; var maxWidth: Len? = null; var maxHeight: Len? = null
    var marginTop: Len = Len.ZERO; var marginRight: Len = Len.ZERO; var marginBottom: Len = Len.ZERO; var marginLeft: Len = Len.ZERO
    var paddingTop: Len = Len.ZERO; var paddingRight: Len = Len.ZERO; var paddingBottom: Len = Len.ZERO; var paddingLeft: Len = Len.ZERO
    var borderTopWidth = 0.0; var borderRightWidth = 0.0; var borderBottomWidth = 0.0; var borderLeftWidth = 0.0
    var borderTopStyle = "none"; var borderRightStyle = "none"; var borderBottomStyle = "none"; var borderLeftStyle = "none"
    var borderTopColor = Color.BLACK; var borderRightColor = Color.BLACK; var borderBottomColor = Color.BLACK; var borderLeftColor = Color.BLACK
    /** radii as (h, v) Len pairs: TL, TR, BR, BL */
    var radii: Array<Pair<Len, Len>> = Array(4) { Len.ZERO to Len.ZERO }
    var top: Len = Len.Auto; var right: Len = Len.Auto; var bottom: Len = Len.Auto; var left: Len = Len.Auto
    var zIndex: Int? = null

    var color = Color.BLACK; var backgroundColor = Color.TRANSPARENT
    var backgrounds: List<BgLayer> = emptyList()
    var masks: List<BgLayer> = emptyList()
    var fontFamily: List<String> = listOf("serif"); var fontSize = 16.0; var fontWeight = 400; var fontStyle = "normal"; var fontVariant = "normal"
    /** [app.palladium.engine.layout.fontOf]'s result for this style and the family list it was made from (checked before reuse). */
    var fontMemo: app.palladium.engine.layout.FontSpec? = null; var fontMemoFamilies: List<String>? = null
    var lineHeight: Double? = null     // px; null = normal
    var lineHeightNum: Double? = null  // multiplier if unitless
    var letterSpacing = 0.0; var wordSpacing = 0.0
    var textAlign = "start"; var textDecorationLine = emptySet<String>(); var textDecorationColor = Color.CURRENT; var textDecorationStyle = "solid"
    var textTransform = "none"; var whiteSpace = "normal"; var textIndent: Len = Len.ZERO; var verticalAlign: Len = Len.Keyword("baseline"); var verticalAlignKw = "baseline"
    var textOverflow = "clip"; var overflowWrap = "normal"; var wordBreak = "normal"; var direction = "ltr"; var tabSize = 8
    var listStyleType = "disc"; var listStylePosition = "outside"; var listStyleImage: String? = null
    var opacity = 1.0
    var boxShadow: List<Shadow> = emptyList(); var textShadow: List<Shadow> = emptyList()
    var transform: List<TransformFn> = emptyList(); var transformOriginX: Len = Len.Abs(0.0, 50.0); var transformOriginY: Len = Len.Abs(0.0, 50.0)
    var translate: List<TransformFn> = emptyList()
    var cursor = "auto"; var pointerEvents = "auto"; var userSelect = "auto"
    var filter: String = "none"; var backdropFilter = "none"
    var content: String? = null // raw `content` value for pseudo-elements
    var counterReset: String = "none"; var counterIncrement: String = "none"
    var quotes: String = "auto"

    // flex
    var flexDirection = "row"; var flexWrap = "nowrap"; var flexGrow = 0.0; var flexShrink = 1.0; var flexBasis: Len = Len.Auto
    var justifyContent = "normal"; var alignItems = "normal"; var alignSelf = "auto"; var alignContent = "normal"; var justifyItems = "normal"; var justifySelf = "auto"
    var order = 0; var rowGap: Len = Len.ZERO; var columnGap: Len = Len.ZERO
    // grid
    var gridTemplateColumns: GridTemplate? = null; var gridTemplateRows: GridTemplate? = null; var gridTemplateAreas: List<List<String>>? = null
    var gridAutoColumns: List<Track> = listOf(Track.Kw("auto")); var gridAutoRows: List<Track> = listOf(Track.Kw("auto")); var gridAutoFlow = "row"
    var gridRowStart = "auto"; var gridRowEnd = "auto"; var gridColumnStart = "auto"; var gridColumnEnd = "auto"
    // table
    var tableLayout = "auto"; var borderCollapse = "separate"; var borderSpacingH = 0.0; var borderSpacingV = 0.0; var captionSide = "top"; var emptyCells = "show"
    // multicol
    var columnCount: Int? = null; var columnWidth: Len = Len.Auto; var columnRuleWidth = 0.0; var columnRuleColor = Color.CURRENT
    // misc
    var objectFit = "fill"; var objectPositionX: Len = Len.Abs(0.0, 50.0); var objectPositionY: Len = Len.Abs(0.0, 50.0)
    var aspectRatio: Double? = null
    var outlineWidth = 0.0; var outlineStyle = "none"; var outlineColor = Color.CURRENT; var outlineOffset = 0.0
    var transitions: List<Transition> = emptyList(); var animations: List<AnimationSpec> = emptyList()
    var mixBlendMode = "normal"; var isolation = "auto"; var willChange = "auto"; var clipPath = "none"; var clip = "auto"; var contain = "none"
    var lineClamp: Int? = null
    var webkitTextFillColor: Int? = null; var appearance = "auto"; var resize = "none"; var scrollBehavior = "auto"; var textSizeAdjust = "auto"; var colorScheme = "normal"; var accentColor: Int? = null
    var caretColor: Int? = null; var fontStretch = "normal"; var fontVariation = "normal"; var hyphens = "manual"; var writingMode = "horizontal-tb"; var textWrap = "wrap"
    var customProps: Map<String, String> = emptyMap()
    /** All resolved longhand values (also used for getComputedStyle and SVG presentation attributes). */
    var raw: Map<String, String> = emptyMap()

    val borderBoxSizing get() = boxSizing == "border-box"
    val isOutOfFlow get() = position == "absolute" || position == "fixed"
    val isFloated get() = float != "none" && !isOutOfFlow
    val lineHeightPx: Double get() = lineHeight ?: (lineHeightNum?.let { it * fontSize } ?: (fontSize * 1.2))
    val isPositioned get() = position != "static"
    val clipsOverflow get() = overflowX != "visible" || overflowY != "visible"
}

object GridParser {
    fun parse(v: String, u: UnitCtx): GridTemplate? {
        val s = v.trim()
        if (s == "none" || s.isEmpty()) return null
        val toks = TopLevel.splitSpace(s)
        val tracks = ArrayList<Track>(); val names = ArrayList<List<String>>()
        var pending = ArrayList<String>()
        for (t in toks) {
            if (t.startsWith("[") && t.endsWith("]")) { pending.addAll(Scan.splitWs(t.substring(1, t.length - 1).trim())); continue }
            names.add(pending); pending = ArrayList()
            tracks.add(track(t, u) ?: return null)
        }
        names.add(pending)
        return GridTemplate(tracks, names)
    }

    fun track(t0: String, u: UnitCtx): Track? {
        val t = t0.trim().lowercase()
        if (t.endsWith("fr")) return t.dropLast(2).toDoubleFast()?.let { Track.Fr(it) }
        if (t == "auto" || t == "min-content" || t == "max-content") return Track.Kw(t)
        if (t.startsWith("minmax(")) {
            val a = TopLevel.splitComma(t.substring(7, t.length - 1)); if (a.size != 2) return null
            return Track.MinMax(track(a[0], u) ?: return null, track(a[1], u) ?: return null)
        }
        if (t.startsWith("fit-content(")) return LenParser.parse(t.substring(12, t.length - 1), u)?.let { Track.FitContent(it) }
        if (t.startsWith("repeat(")) {
            val a = TopLevel.splitComma(t.substring(7, t.length - 1)); if (a.size != 2) return null
            val inner = parse(a[1], u) ?: return null
            val kind = if (a[0] == "auto-fill" || a[0] == "auto-fit") a[0] else "n"
            val count = a[0].toIntOrNull() ?: 1
            return Track.Repeat(count, kind, inner.tracks, inner.lineNames)
        }
        return LenParser.parse(t, u)?.let { Track.Fixed(it) }
    }
}

object Easing {
    fun parse(s: String): TimingFn = when (val t = s.trim().lowercase()) {
        "linear" -> TimingFn("linear")
        "ease" -> TimingFn("bezier", 0.25, 0.1, 0.25, 1.0)
        "ease-in" -> TimingFn("bezier", 0.42, 0.0, 1.0, 1.0)
        "ease-out" -> TimingFn("bezier", 0.0, 0.0, 0.58, 1.0)
        "ease-in-out" -> TimingFn("bezier", 0.42, 0.0, 0.58, 1.0)
        "step-start" -> TimingFn("steps", steps = 1, jumpStart = true)
        "step-end" -> TimingFn("steps", steps = 1)
        else -> when {
            t.startsWith("cubic-bezier(") -> t.substring(13, t.length - 1).split(',').map { it.trim().toDoubleFast() ?: 0.0 }.let { if (it.size == 4) TimingFn("bezier", it[0], it[1], it[2], it[3]) else parse("ease") }
            t.startsWith("steps(") -> t.substring(6, t.length - 1).split(',').map { it.trim() }.let { TimingFn("steps", steps = it[0].toIntOrNull() ?: 1, jumpStart = it.getOrNull(1) in setOf("start", "jump-start", "jump-both")) }
            else -> parse("ease")
        }
    }

    fun eval(f: TimingFn, x: Double): Double = when (f.kind) {
        "linear" -> x
        "steps" -> { val n = f.steps; val v = if (f.jumpStart) ceil(x * n) / n else floor(x * n) / n; v.coerceIn(0.0, 1.0) }
        else -> {
            if (x <= 0) 0.0 else if (x >= 1) 1.0 else {
                // solve bezier x(t)=x by bisection
                var lo = 0.0; var hi = 1.0; var t = x
                fun bx(t: Double) = 3 * (1 - t).pow(2) * t * f.a + 3 * (1 - t) * t * t * f.c + t.pow(3)
                fun by(t: Double) = 3 * (1 - t).pow(2) * t * f.b + 3 * (1 - t) * t * t * f.d + t.pow(3)
                repeat(30) { t = (lo + hi) / 2; if (bx(t) < x) lo = t else hi = t }
                by(t)
            }
        }
    }
}

/** Create an anonymous style that inherits inheritable properties from [p]. */
fun ComputedStyle.Companion.inheriting(p: ComputedStyle, display: String): ComputedStyle {
    val s = ComputedStyle()
    s.display = display
    s.color = p.color; s.fontFamily = p.fontFamily; s.fontSize = p.fontSize; s.fontWeight = p.fontWeight; s.fontStyle = p.fontStyle; s.fontVariant = p.fontVariant; s.fontStretch = p.fontStretch; s.fontVariation = p.fontVariation
    s.lineHeight = p.lineHeight; s.lineHeightNum = p.lineHeightNum; s.letterSpacing = p.letterSpacing; s.wordSpacing = p.wordSpacing
    s.textAlign = p.textAlign; s.textIndent = p.textIndent; s.textTransform = p.textTransform; s.whiteSpace = p.whiteSpace; s.visibility = p.visibility
    s.cursor = p.cursor; s.direction = p.direction; s.listStyleType = p.listStyleType; s.listStylePosition = p.listStylePosition; s.listStyleImage = p.listStyleImage
    s.borderCollapse = p.borderCollapse; s.borderSpacingH = p.borderSpacingH; s.borderSpacingV = p.borderSpacingV; s.captionSide = p.captionSide; s.emptyCells = p.emptyCells
    s.tabSize = p.tabSize; s.textShadow = p.textShadow; s.overflowWrap = p.overflowWrap; s.wordBreak = p.wordBreak; s.hyphens = p.hyphens; s.pointerEvents = p.pointerEvents
    s.userSelect = p.userSelect; s.customProps = p.customProps; s.quotes = p.quotes; s.writingMode = p.writingMode; s.textWrap = p.textWrap; s.webkitTextFillColor = p.webkitTextFillColor
    s.accentColor = p.accentColor; s.caretColor = p.caretColor; s.colorScheme = p.colorScheme
    return s
}
