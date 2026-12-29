package app.palladium.engine.css

import kotlin.math.*

/** The environment a page is styled in (media queries, viewport units). [deviceW]/[deviceH] are the screen in CSS px (`device-width`, `screen.width`). */
class Env(val vw: Double, val vh: Double, val darkMode: Boolean = false, val resolution: Double = 1.0, val rootFontSize: Double = 16.0, val deviceW: Double = vw, val deviceH: Double = vh, val scripting: Boolean = false)

object StyleBuilder {
    val INHERITED = setOf(
        "color", "font-family", "font-size", "font-style", "font-variant", "font-weight", "font-stretch", "font-variation-settings", "line-height", "letter-spacing", "word-spacing", "text-align", "text-indent", "text-transform",
        "white-space", "visibility", "cursor", "direction", "list-style-type", "list-style-position", "list-style-image", "quotes", "border-collapse", "border-spacing-h", "border-spacing-v",
        "caption-side", "empty-cells", "tab-size", "text-shadow", "overflow-wrap", "word-break", "hyphens", "pointer-events", "color-scheme", "accent-color", "caret-color", "-webkit-text-fill-color",
        "writing-mode", "text-wrap", "text-size-adjust", "fill", "stroke", "stroke-width", "stroke-linecap", "stroke-linejoin", "stroke-opacity", "fill-opacity", "fill-rule", "stroke-dasharray",
        "stroke-dashoffset", "stroke-miterlimit", "clip-rule", "text-anchor", "dominant-baseline", "marker-start", "marker-mid", "marker-end", "paint-order", "shape-rendering", "user-select", "font-kerning", "text-rendering",
    )

    val INITIAL: Map<String, String> = mapOf(
        "display" to "inline", "position" to "static", "float" to "none", "clear" to "none", "color" to "canvastext", "visibility" to "visible",
        "font-size" to "medium", "font-weight" to "normal", "font-style" to "normal", "line-height" to "normal", "text-align" to "start", "white-space" to "normal",
        "text-transform" to "none", "cursor" to "auto", "direction" to "ltr", "list-style-type" to "disc", "list-style-position" to "outside", "list-style-image" to "none",
        "fill" to "black", "stroke" to "none", "stroke-width" to "1", "fill-opacity" to "1", "stroke-opacity" to "1", "fill-rule" to "nonzero", "opacity" to "1",
        "border-collapse" to "separate", "pointer-events" to "auto", "font-family" to "serif", "letter-spacing" to "normal", "word-spacing" to "normal", "text-indent" to "0",
        "border-spacing-h" to "0", "border-spacing-v" to "0", "caption-side" to "top", "empty-cells" to "show", "tab-size" to "8", "overflow-wrap" to "normal", "word-break" to "normal",
    )

    private val FONT_SIZE_KW = mapOf("xx-small" to 9.0, "x-small" to 10.0, "small" to 13.0, "medium" to 16.0, "large" to 18.0, "x-large" to 24.0, "xx-large" to 32.0, "xxx-large" to 48.0)

    fun build(m: Map<String, String>, parent: ComputedStyle?, env: Env, custom: Map<String, String>): ComputedStyle {
        val cs = ComputedStyle()
        cs.customProps = custom
        cs.raw = m
        val pfs = parent?.fontSize ?: 16.0
        // font-size first
        val fsv = m["font-size"]
        cs.fontSize = when {
            fsv == null -> pfs
            else -> fontSize(fsv, pfs, env)
        }
        val u = UnitCtx(cs.fontSize, env.rootFontSize, env.vw, env.vh, pfs)
        fun len(p: String, def: Len): Len = m[p]?.let { LenParser.parse(it, u) } ?: def
        fun lenAllowNum(p: String, def: Len): Len = m[p]?.let { LenParser.parse(it, u, true) } ?: def
        fun str(p: String, def: String) = m[p]?.lowercase() ?: def
        fun color(p: String, def: Int): Int = m[p]?.let { Color.parse(resolveSystemColor(it, env)) } ?: def

        cs.display = str("display", "inline")
        cs.position = str("position", "static")
        cs.float = str("float", "none").let { if (it == "inline-start") "left" else if (it == "inline-end") "right" else it }
        cs.clear = str("clear", "none")
        cs.visibility = str("visibility", parent?.visibility ?: "visible")
        cs.overflowX = str("overflow-x", "visible").let { if (it == "clip") "hidden" else it }
        cs.overflowY = str("overflow-y", "visible").let { if (it == "clip") "hidden" else it }
        if (cs.overflowX == "visible" && cs.overflowY != "visible") cs.overflowX = "auto"
        if (cs.overflowY == "visible" && cs.overflowX != "visible") cs.overflowY = "auto"
        cs.boxSizing = str("box-sizing", "content-box")
        cs.width = len("width", Len.Auto); cs.height = len("height", Len.Auto)
        cs.minWidth = len("min-width", Len.Auto); cs.minHeight = len("min-height", Len.Auto)
        cs.maxWidth = m["max-width"]?.let { if (it == "none") null else LenParser.parse(it, u) }
        cs.maxHeight = m["max-height"]?.let { if (it == "none") null else LenParser.parse(it, u) }
        cs.marginTop = len("margin-top", Len.ZERO); cs.marginRight = len("margin-right", Len.ZERO); cs.marginBottom = len("margin-bottom", Len.ZERO); cs.marginLeft = len("margin-left", Len.ZERO)
        cs.paddingTop = len("padding-top", Len.ZERO); cs.paddingRight = len("padding-right", Len.ZERO); cs.paddingBottom = len("padding-bottom", Len.ZERO); cs.paddingLeft = len("padding-left", Len.ZERO)
        cs.color = m["color"]?.let { Color.parse(resolveSystemColor(it, env)).let { c -> if (c == Color.CURRENT) parent?.color else c } } ?: parent?.color ?: Color.BLACK
        fun bw(side: String): Double {
            val st = str("border-$side-style", "none"); if (st == "none" || st == "hidden") return 0.0
            val w = m["border-$side-width"] ?: "medium"
            return when (w.lowercase()) { "thin" -> 1.0; "medium" -> 3.0; "thick" -> 5.0; else -> LenParser.parse(w, u)?.resolve(0.0) ?: 3.0 }
        }
        cs.borderTopWidth = bw("top"); cs.borderRightWidth = bw("right"); cs.borderBottomWidth = bw("bottom"); cs.borderLeftWidth = bw("left")
        cs.borderTopStyle = str("border-top-style", "none"); cs.borderRightStyle = str("border-right-style", "none"); cs.borderBottomStyle = str("border-bottom-style", "none"); cs.borderLeftStyle = str("border-left-style", "none")
        fun bc(side: String) = color("border-$side-color", Color.CURRENT).let { if (it == Color.CURRENT) cs.color else it }
        cs.borderTopColor = bc("top"); cs.borderRightColor = bc("right"); cs.borderBottomColor = bc("bottom"); cs.borderLeftColor = bc("left")
        val rn = listOf("top-left", "top-right", "bottom-right", "bottom-left")
        for (i in 0..3) {
            val parts = TopLevel.splitSpace(m["border-${rn[i]}-radius"] ?: "0")
            val h = LenParser.parse(parts.getOrElse(0) { "0" }, u) ?: Len.ZERO
            val v = LenParser.parse(parts.getOrElse(1) { parts.getOrElse(0) { "0" } }, u) ?: h
            cs.radii[i] = h to v
        }
        cs.top = len("top", Len.Auto); cs.right = len("right", Len.Auto); cs.bottom = len("bottom", Len.Auto); cs.left = len("left", Len.Auto)
        cs.zIndex = m["z-index"]?.trim()?.toIntOrNull()
        cs.backgroundColor = color("background-color", Color.TRANSPARENT).let { if (it == Color.CURRENT) cs.color else it }
        cs.backgrounds = backgrounds(m, u, cs.color)
        if (m.containsKey("mask-image")) cs.masks = backgrounds(m, u, cs.color, "mask")

        // fonts
        cs.fontFamily = m["font-family"]?.let { families(it) } ?: parent?.fontFamily ?: listOf("serif")
        cs.fontWeight = m["font-weight"]?.let { weight(it, parent?.fontWeight ?: 400) } ?: parent?.fontWeight ?: 400
        cs.fontStyle = m["font-style"]?.lowercase()?.let { if (it.startsWith("oblique")) "italic" else it } ?: parent?.fontStyle ?: "normal"
        cs.fontVariant = str("font-variant", parent?.fontVariant ?: "normal")
        cs.fontStretch = str("font-stretch", parent?.fontStretch ?: "normal")
        cs.fontVariation = m["font-variation-settings"]?.trim()?.ifEmpty { null } ?: parent?.fontVariation ?: "normal"
        val lh = m["line-height"]
        if (lh == null) { cs.lineHeight = parent?.lineHeight; cs.lineHeightNum = parent?.lineHeightNum }
        else when {
            lh == "normal" -> {}
            lh.toDoubleFast() != null -> cs.lineHeightNum = lh.toDouble()
            else -> LenParser.parse(lh, u)?.let { cs.lineHeight = it.resolve(cs.fontSize) }
        }
        cs.letterSpacing = m["letter-spacing"]?.let { if (it == "normal") 0.0 else LenParser.parse(it, u)?.resolve(cs.fontSize) } ?: parent?.letterSpacing ?: 0.0
        cs.wordSpacing = m["word-spacing"]?.let { if (it == "normal") 0.0 else LenParser.parse(it, u)?.resolve(cs.fontSize) } ?: parent?.wordSpacing ?: 0.0
        cs.textAlign = str("text-align", parent?.textAlign ?: "start")
        cs.textTransform = str("text-transform", parent?.textTransform ?: "none")
        cs.whiteSpace = str("white-space", parent?.whiteSpace ?: "normal")
        cs.textIndent = m["text-indent"]?.let { LenParser.parse(it.substringBefore(' '), u) } ?: parent?.textIndent ?: Len.ZERO
        cs.direction = str("direction", parent?.direction ?: "ltr")
        cs.tabSize = m["tab-size"]?.toIntOrNull() ?: parent?.tabSize ?: 8
        cs.overflowWrap = str("overflow-wrap", parent?.overflowWrap ?: "normal")
        cs.wordBreak = str("word-break", parent?.wordBreak ?: "normal")
        cs.hyphens = str("hyphens", parent?.hyphens ?: "manual")
        cs.textWrap = str("text-wrap", parent?.textWrap ?: "wrap")
        cs.textOverflow = str("text-overflow", "clip")
        cs.textDecorationLine = (m["text-decoration-line"] ?: "none").split(' ').filter { it in SET_STYLEBUILDER_1 }.toSet()
        cs.textDecorationStyle = str("text-decoration-style", "solid")
        cs.textDecorationColor = color("text-decoration-color", Color.CURRENT)
        m["vertical-align"]?.lowercase()?.let { va ->
            cs.verticalAlignKw = va
            if (va !in SET_STYLEBUILDER_2) {
                LenParser.parse(va, u)?.let { cs.verticalAlign = it; cs.verticalAlignKw = "length" }
            }
        }
        cs.listStyleType = str("list-style-type", parent?.listStyleType ?: "disc")
        cs.listStylePosition = str("list-style-position", parent?.listStylePosition ?: "outside")
        cs.listStyleImage = m["list-style-image"]?.let { if (it == "none") null else it } ?: if (m.containsKey("list-style-image")) null else parent?.listStyleImage
        cs.opacity = m["opacity"]?.trim()?.let { if (it.endsWith("%")) it.dropLast(1).toDoubleFast()?.div(100) else it.toDoubleFast() }?.coerceIn(0.0, 1.0) ?: 1.0
        cs.boxShadow = shadows(m["box-shadow"], u, cs.color)
        cs.textShadow = m["text-shadow"]?.let { shadows(it, u, cs.color) } ?: parent?.textShadow ?: emptyList()
        cs.transform = transform(m["transform"], u)
        cs.translate = m["translate"]?.let { t -> val p = TopLevel.splitSpace(t).mapNotNull { LenParser.parse(it, u) }; if (p.isNotEmpty() && t != "none") listOf(TransformFn("translate", p, emptyList())) else emptyList() } ?: emptyList()
        m["transform-origin"]?.let { to ->
            val p = TopLevel.splitSpace(to).map { posKw(it, u) }
            if (p.isNotEmpty()) {
                val first = TopLevel.splitSpace(to)[0]
                if (first == "top" || first == "bottom") { cs.transformOriginY = p[0]; if (p.size > 1) cs.transformOriginX = p[1] }
                else { cs.transformOriginX = p[0]; if (p.size > 1) cs.transformOriginY = p[1] }
            }
        }
        cs.cursor = str("cursor", parent?.cursor ?: "auto").substringAfterLast(',').trim()
        cs.pointerEvents = str("pointer-events", parent?.pointerEvents ?: "auto")
        cs.userSelect = str("user-select", parent?.userSelect ?: "auto")
        cs.filter = str("filter", "none"); cs.backdropFilter = str("backdrop-filter", "none")
        cs.content = m["content"]
        cs.counterReset = str("counter-reset", "none"); cs.counterIncrement = str("counter-increment", "none")
        cs.quotes = str("quotes", parent?.quotes ?: "auto")

        // flex & grid
        cs.flexDirection = str("flex-direction", "row"); cs.flexWrap = str("flex-wrap", "nowrap")
        cs.flexGrow = m["flex-grow"]?.toDoubleFast()?.coerceAtLeast(0.0) ?: 0.0
        cs.flexShrink = m["flex-shrink"]?.toDoubleFast()?.coerceAtLeast(0.0) ?: 1.0
        cs.flexBasis = len("flex-basis", Len.Auto).let { if (m["flex-basis"] == "content") Len.Keyword("max-content") else it }
        cs.justifyContent = str("justify-content", "normal"); cs.alignItems = str("align-items", "normal"); cs.alignSelf = str("align-self", "auto"); cs.alignContent = str("align-content", "normal")
        cs.justifyItems = str("justify-items", "normal"); cs.justifySelf = str("justify-self", "auto")
        cs.order = m["order"]?.trim()?.toIntOrNull() ?: 0
        cs.rowGap = m["row-gap"]?.let { if (it == "normal") Len.ZERO else LenParser.parse(it, u) } ?: Len.ZERO
        cs.columnGap = m["column-gap"]?.let { if (it == "normal") Len.ZERO else LenParser.parse(it, u) } ?: Len.ZERO
        cs.gridTemplateColumns = m["grid-template-columns"]?.let { GridParser.parse(it, u) }
        cs.gridTemplateRows = m["grid-template-rows"]?.let { GridParser.parse(it, u) }
        cs.gridTemplateAreas = m["grid-template-areas"]?.let { a ->
            if (a == "none") null else AREA_ROW.findAll(a).map { mm -> Scan.splitWs((mm.groupValues[1] + mm.groupValues[2]).trim()) }.toList()
        }
        m["grid-auto-columns"]?.let { cs.gridAutoColumns = TopLevel.splitSpace(it).mapNotNull { t -> GridParser.track(t, u) }.ifEmpty { listOf(Track.Kw("auto")) } }
        m["grid-auto-rows"]?.let { cs.gridAutoRows = TopLevel.splitSpace(it).mapNotNull { t -> GridParser.track(t, u) }.ifEmpty { listOf(Track.Kw("auto")) } }
        cs.gridAutoFlow = str("grid-auto-flow", "row")
        cs.gridRowStart = str("grid-row-start", "auto"); cs.gridRowEnd = str("grid-row-end", "auto"); cs.gridColumnStart = str("grid-column-start", "auto"); cs.gridColumnEnd = str("grid-column-end", "auto")

        cs.tableLayout = str("table-layout", "auto"); cs.borderCollapse = str("border-collapse", parent?.borderCollapse ?: "separate")
        cs.borderSpacingH = m["border-spacing-h"]?.let { LenParser.parse(it, u)?.resolve(0.0) } ?: parent?.borderSpacingH ?: 0.0
        cs.borderSpacingV = m["border-spacing-v"]?.let { LenParser.parse(it, u)?.resolve(0.0) } ?: parent?.borderSpacingV ?: 0.0
        cs.captionSide = str("caption-side", parent?.captionSide ?: "top"); cs.emptyCells = str("empty-cells", parent?.emptyCells ?: "show")
        cs.columnCount = m["column-count"]?.toIntOrNull(); cs.columnWidth = len("column-width", Len.Auto)
        cs.objectFit = str("object-fit", "fill")
        m["object-position"]?.let { op -> val p = TopLevel.splitSpace(op).map { posKw(it, u) }; if (p.isNotEmpty()) { cs.objectPositionX = p[0]; if (p.size > 1) cs.objectPositionY = p[1] } }
        cs.aspectRatio = m["aspect-ratio"]?.let { ar -> val t = ar.replace("auto", "").trim(); if (t.contains('/')) { val (a, b) = t.split('/'); val x = a.trim().toDoubleFast(); val y = b.trim().toDoubleFast(); if (x != null && y != null && y != 0.0) x / y else null } else t.toDoubleFast() }
        cs.outlineStyle = str("outline-style", "none")
        cs.outlineWidth = if (cs.outlineStyle == "none") 0.0 else (m["outline-width"] ?: "medium").let { when (it) { "thin" -> 1.0; "medium" -> 3.0; "thick" -> 5.0; else -> LenParser.parse(it, u)?.resolve(0.0) ?: 3.0 } }
        cs.outlineColor = color("outline-color", Color.CURRENT).let { if (it == Color.CURRENT) cs.color else it }
        cs.outlineOffset = m["outline-offset"]?.let { LenParser.parse(it, u)?.resolve(0.0) } ?: 0.0
        cs.mixBlendMode = str("mix-blend-mode", "normal"); cs.isolation = str("isolation", "auto"); cs.clipPath = str("clip-path", "none"); cs.clip = str("clip", "auto"); cs.willChange = str("will-change", "auto"); cs.contain = str("contain", "none")
        cs.lineClamp = m["line-clamp"]?.toIntOrNull()
        cs.webkitTextFillColor = m["-webkit-text-fill-color"]?.let { Color.parse(it) }?.let { if (it == Color.CURRENT) cs.color else it } ?: parent?.webkitTextFillColor
        cs.appearance = str("appearance", "auto"); cs.resize = str("resize", "none"); cs.scrollBehavior = str("scroll-behavior", "auto")
        cs.accentColor = m["accent-color"]?.let { Color.parse(it) } ?: parent?.accentColor
        cs.caretColor = m["caret-color"]?.let { Color.parse(it) } ?: parent?.caretColor
        cs.colorScheme = str("color-scheme", parent?.colorScheme ?: "normal")
        cs.writingMode = str("writing-mode", parent?.writingMode ?: "horizontal-tb")
        cs.transitions = transitions(m, u)
        cs.animations = animations(m, u)
        return cs
    }

    private fun resolveSystemColor(v: String, env: Env): String = when (v.lowercase()) {
        "canvastext", "windowtext", "buttontext", "fieldtext", "linktext" -> if (env.darkMode) "#ffffff" else "#000000"
        "canvas", "window", "field", "buttonface", "background" -> if (env.darkMode) "#121212" else "#ffffff"
        "graytext" -> "#808080"; "highlight" -> "#3584e4"; "highlighttext" -> "#ffffff"; "mark" -> "#ffff00"; "marktext" -> "#000000"; "accentcolor" -> "#3584e4"; "accentcolortext" -> "#ffffff"
        else -> v
    }

    private fun fontSize(v: String, parentSize: Double, env: Env): Double {
        val l = v.trim().lowercase()
        FONT_SIZE_KW[l]?.let { return it }
        if (l == "smaller") return parentSize / 1.2
        if (l == "larger") return parentSize * 1.2
        val u = UnitCtx(parentSize, env.rootFontSize, env.vw, env.vh, parentSize)
        val len = LenParser.parse(l, u) ?: return parentSize
        return max(0.0, len.resolve(parentSize))
    }

    private fun weight(v: String, parent: Int): Int = when (val l = v.trim().lowercase()) {
        "normal" -> 400; "bold" -> 700
        "bolder" -> if (parent < 400) 400 else if (parent < 600) 700 else 900
        "lighter" -> if (parent < 600) 100 else if (parent < 800) 400 else 700
        else -> l.toDoubleFast()?.toInt()?.coerceIn(1, 1000) ?: parent
    }

    fun families(v: String): List<String> = TopLevel.splitComma(v).map { it.trim().trim('"', '\'') }.filter { it.isNotEmpty() }

    private fun posKw(t: String, u: UnitCtx): Len = when (t.lowercase()) {
        "left", "top" -> Len.Abs(0.0, 0.0); "center" -> Len.Abs(0.0, 50.0); "right", "bottom" -> Len.Abs(0.0, 100.0)
        else -> LenParser.parse(t, u) ?: Len.Abs(0.0, 50.0)
    }

    private fun backgrounds(m: Map<String, String>, u: UnitCtx, color: Int, prefix: String = "background"): List<BgLayer> {
        val imgs = TopLevel.splitComma(m["$prefix-image"] ?: "none")
        if (imgs.size == 1 && imgs[0] == "none") return emptyList()
        fun list(p0: String, def: String): List<String> { val p = if (prefix == "background") p0 else p0.replace("background-", "$prefix-"); return TopLevel.splitComma(m[p] ?: def).ifEmpty { listOf(def) } }
        val pos = list("background-position", "0% 0%"); val size = list("background-size", "auto"); val rep = list("background-repeat", "repeat")
        val att = list("background-attachment", "scroll"); val org = list("background-origin", "padding-box"); val clip = list("background-clip", "border-box")
        val out = ArrayList<BgLayer>()
        for ((i, im) in imgs.withIndex()) {
            val image = bgImage(im, u, color) ?: if (im.trim() == "none") null else continue
            val p = TopLevel.splitSpace(pos[i % pos.size]).let { toks ->
                // handle "right 10px top 5px" 4-value form
                if (toks.size == 4) {
                    fun edge(kw: String, off: String): Len { val o = LenParser.parse(off, u) ?: Len.ZERO; return if (kw == "right" || kw == "bottom") Len.Sum(Len.Abs(0.0, 100.0), Len.Mul(o, -1.0)) else o }
                    if (toks[0] == "top" || toks[0] == "bottom") listOf(edge(toks[2], toks[3]), edge(toks[0], toks[1])) else listOf(edge(toks[0], toks[1]), edge(toks[2], toks[3]))
                } else {
                    val f = toks.getOrElse(0) { "0%" }; val s = toks.getOrElse(1) { "center" }
                    val mapped = toks.map { posKw(it, u) }
                    if (toks.size == 1) { if (f == "top" || f == "bottom") listOf(Len.Abs(0.0, 50.0), mapped[0]) else listOf(mapped[0], Len.Abs(0.0, 50.0)) }
                    else if (f == "top" || f == "bottom" || s == "left" || s == "right") listOf(mapped[1], mapped[0]) else listOf(mapped[0], mapped[1])
                }
            }
            val sz = size[i % size.size].lowercase()
            var mode = "explicit"; var sw: Len = Len.Auto; var sh: Len = Len.Auto
            if (sz == "cover" || sz == "contain") mode = sz else { val t = TopLevel.splitSpace(sz); sw = LenParser.parse(t[0], u) ?: Len.Auto; sh = t.getOrNull(1)?.let { LenParser.parse(it, u) } ?: Len.Auto }
            val r = rep[i % rep.size].lowercase()
            val (rx, ry) = when (r) { "repeat-x" -> "repeat" to "no-repeat"; "repeat-y" -> "no-repeat" to "repeat"; else -> TopLevel.splitSpace(r).let { tk -> tk[0] to tk.getOrElse(1) { tk[0] } } }
            if (image != null) out.add(BgLayer(image, p[0], p[1], mode, sw, sh, rx, ry, att[i % att.size], org[i % org.size], clip[i % clip.size]))
        }
        return out
    }

    private fun bgImage(v: String, u: UnitCtx, color: Int): BgImage? {
        val t = v.trim()
        if (t.startsWith("url(", true)) return BgImage.Url(unurl(t))
        if (t.startsWith("image-set(", true) || t.startsWith("-webkit-image-set(", true)) {
            val first = TopLevel.splitComma(t.substring(t.indexOf('(') + 1, t.lastIndexOf(')'))).firstOrNull() ?: return null
            val tok = TopLevel.splitSpace(first).first()
            return if (tok.startsWith("url(", true)) BgImage.Url(unurl(tok)) else BgImage.Url(tok.trim('"', '\''))
        }
        Gradients.parse(t, u, color)?.let { return BgImage.Grad(it) }
        return null
    }
    fun unurl(t: String): String {
        val raw = t.substring(t.indexOf('(') + 1, t.lastIndexOf(')')).trim()
        val quoted = raw.length >= 2 && raw.first() in "\"'" && raw.first() == raw.last()
        val value = if (quoted) raw.substring(1, raw.lastIndex) else raw
        if ('\\' !in value) return value

        return buildString(value.length) {
            var i = 0
            while (i < value.length) {
                val c = value[i++]
                if (c != '\\') {
                    append(c)
                    continue
                }
                val next = value.getOrNull(i) ?: break
                if (next in CSS_NEWLINES) {
                    i += if (next == '\r' && value.getOrNull(i + 1) == '\n') 2 else 1
                    continue
                }
                val start = i
                while (i < minOf(value.length, start + 6) && value[i] in CSS_HEX_DIGITS) i++
                if (i == start) {
                    append(value[i++])
                } else {
                    val code = value.substring(start, i).toInt(16)
                    appendCodePoint(if (code == 0 || code in 0xD800..0xDFFF || code > 0x10FFFF) 0xFFFD else code)
                    val space = value.getOrNull(i)
                    if (space == ' ' || space == '\t' || space != null && space in CSS_NEWLINES) {
                        i += if (space == '\r' && value.getOrNull(i + 1) == '\n') 2 else 1
                    }
                }
            }
        }
    }

    private const val CSS_NEWLINES = "\r\n\u000C"
    private const val CSS_HEX_DIGITS = "0123456789abcdefABCDEF"

    private fun shadows(v: String?, u: UnitCtx, color: Int): List<Shadow> {
        if (v == null || v == "none") return emptyList()
        return TopLevel.splitComma(v).mapNotNull { s ->
            var inset = false; var col = color; val nums = ArrayList<Double>()
            for (t in TopLevel.splitSpace(s)) {
                if (t == "inset") inset = true
                else { val c = Color.parse(t); if (c != null) col = if (c == Color.CURRENT) color else c else LenParser.parse(t, u)?.let { nums.add(it.resolve(0.0)) } }
            }
            if (nums.size < 2) null else Shadow(nums[0], nums[1], nums.getOrElse(2) { 0.0 }.coerceAtLeast(0.0), nums.getOrElse(3) { 0.0 }, col, inset)
        }
    }

    private fun angle(t: String): Double? {
        val l = t.lowercase()
        return when {
            l.endsWith("deg") -> l.dropLast(3).toDoubleFast()
            l.endsWith("grad") -> l.dropLast(4).toDoubleFast()?.times(0.9)
            l.endsWith("rad") -> l.dropLast(3).toDoubleFast()?.times(180 / PI)
            l.endsWith("turn") -> l.dropLast(4).toDoubleFast()?.times(360)
            l == "0" -> 0.0
            else -> null
        }
    }

    private fun transform(v: String?, u: UnitCtx): List<TransformFn> {
        if (v == null || v == "none") return emptyList()
        val out = ArrayList<TransformFn>()
        for (m in Scan.calls(v)) {
            val name = m.name.lowercase()
            val args = TopLevel.splitComma(m.args).map { it.trim() }
            val lens = ArrayList<Len>(); val angs = ArrayList<Double>()
            for (a in args) {
                val an = angle(a)
                if (an != null && !name.startsWith("translate") && name != "perspective") angs.add(an)
                else if (name.startsWith("scale") || name == "matrix" || name == "matrix3d" || name.startsWith("rotate3d") || (name.startsWith("rotate") && false)) a.toDoubleFast()?.let { lens.add(Len.Abs(it)) }
                else if (name.startsWith("rotate") && an == null) a.toDoubleFast()?.let { lens.add(Len.Abs(it)) }
                else LenParser.parse(a, u, true)?.let { lens.add(it) }
            }
            out.add(TransformFn(name, lens, angs))
        }
        return out
    }

    private fun secs(t: String): Double = t.trim().lowercase().let { if (it.endsWith("ms")) (it.dropLast(2).toDoubleFast() ?: 0.0) / 1000 else if (it.endsWith("s")) it.dropLast(1).toDoubleFast() ?: 0.0 else 0.0 }

    private fun transitions(m: Map<String, String>, u: UnitCtx): List<Transition> {
        val props = TopLevel.splitComma(m["transition-property"] ?: return emptyList())
        if (props.size == 1 && props[0] == "none") return emptyList()
        val dur = TopLevel.splitComma(m["transition-duration"] ?: "0s"); val fn = TopLevel.splitComma(m["transition-timing-function"] ?: "ease"); val del = TopLevel.splitComma(m["transition-delay"] ?: "0s")
        return props.mapIndexed { i, p -> Transition(p.lowercase(), secs(dur[i % dur.size]), Easing.parse(fn[i % fn.size]), secs(del[i % del.size])) }.filter { it.duration > 0 || it.delay != 0.0 }
    }

    private fun animations(m: Map<String, String>, u: UnitCtx): List<AnimationSpec> {
        val names = TopLevel.splitComma(m["animation-name"] ?: return emptyList())
        if (names.size == 1 && names[0] == "none") return emptyList()
        fun l(p: String, d: String) = TopLevel.splitComma(m[p] ?: d)
        val dur = l("animation-duration", "0s"); val fn = l("animation-timing-function", "ease"); val del = l("animation-delay", "0s"); val it = l("animation-iteration-count", "1")
        val dir = l("animation-direction", "normal"); val fill = l("animation-fill-mode", "none"); val ps = l("animation-play-state", "running")
        return names.mapIndexed { i, n -> AnimationSpec(n, secs(dur[i % dur.size]), Easing.parse(fn[i % fn.size]), secs(del[i % del.size]), if (it[i % it.size] == "infinite") Double.POSITIVE_INFINITY else it[i % it.size].toDoubleFast() ?: 1.0, dir[i % dir.size], fill[i % fill.size], ps[i % ps.size] == "paused") }
    }
}

object Gradients {
    fun parse(t: String, u: UnitCtx, currentColor: Int): Gradient? {
        val p = t.indexOf('('); if (p < 0 || !t.endsWith(")")) return null
        val fn = t.substring(0, p).trim().lowercase().removePrefix("-webkit-")
        val repeating = fn.startsWith("repeating-")
        val kind = fn.removePrefix("repeating-")
        if (kind !in SET_STYLEBUILDER_3) return null
        val parts = TopLevel.splitComma(t.substring(p + 1, t.length - 1)).toMutableList()
        if (parts.isEmpty()) return null
        var angle = 180.0; var corner: String? = null; var shape = "ellipse"; var sizeKw = "farthest-corner"
        var cx: Len = Len.Abs(0.0, 50.0); var cy: Len = Len.Abs(0.0, 50.0); var rx: Len? = null; var ry: Len? = null
        val first = parts[0].trim().lowercase()
        when (kind) {
            "linear-gradient" -> {
                if (first.startsWith("to ")) { corner = first.removePrefix("to ").trim(); parts.removeAt(0) }
                else if (Scan.isAngle(first) || first == "0") { angle = angleOf(first); parts.removeAt(0) }
            }
            "radial-gradient" -> {
                val isCfg = !Color.parse(first.substringBefore(' ')).let { it != null } && (first.contains("circle") || first.contains("ellipse") || first.contains("closest") || first.contains("farthest") || first.contains(" at ") || first.startsWith("at ") || first[0].isDigit())
                if (isCfg) {
                    parts.removeAt(0)
                    val pre = first.substringBefore(" at ").let { if (first.startsWith("at ")) "" else it }
                    val at = if (first.contains("at ")) first.substringAfter("at ").trim() else ""
                    for (w in TopLevel.splitSpace(pre)) when { w == "circle" || w == "ellipse" -> shape = w; w.contains("closest") || w.contains("farthest") -> sizeKw = w; else -> LenParser.parse(w, u)?.let { if (rx == null) rx = it else ry = it } }
                    if (rx != null && ry == null) { ry = rx; if (shape == "ellipse") shape = "circle" }
                    if (at.isNotEmpty()) { val q = TopLevel.splitSpace(at).map { pk(it, u) }; cx = q[0]; if (q.size > 1) cy = q[1] }
                }
            }
            "conic-gradient" -> {
                if (first.startsWith("from ") || first.startsWith("at ")) {
                    parts.removeAt(0)
                    if (first.startsWith("from ")) angle = angleOf(first.removePrefix("from ").substringBefore(" at ").trim())
                    if (first.contains("at ")) { val q = TopLevel.splitSpace(first.substringAfter("at ").trim()).map { pk(it, u) }; cx = q[0]; if (q.size > 1) cy = q[1] }
                } else angle = 0.0
            }
        }
        val stops = ArrayList<GradientStop>()
        for (s in parts) {
            val toks = TopLevel.splitSpace(s)
            val ci = toks.indexOfFirst { Color.parse(it) != null }
            if (ci < 0) {
                // interpolation hint or invalid: skip hints
                continue
            }
            var c = Color.parse(toks[ci])!!; if (c == Color.CURRENT) c = currentColor
            val ps = toks.filterIndexed { i, _ -> i != ci }.mapNotNull { x -> LenParser.parse(x, u) ?: angOrNull(x) }
            if (ps.isEmpty()) stops.add(GradientStop(c, null)) else ps.forEach { stops.add(GradientStop(c, it)) }
        }
        if (stops.size < 2 && stops.isEmpty()) return null
        return Gradient(kind, repeating, angle, corner, shape, sizeKw, cx, cy, stops, rx, ry)
    }
    private fun angOrNull(x: String): Len? = if (Scan.isAngle(x)) Len.Abs(0.0, angleOf(x) / 360 * 100) else null
    private fun angleOf(t: String): Double {
        val l = t.lowercase()
        return when {
            l.endsWith("deg") -> l.dropLast(3).toDouble()
            l.endsWith("grad") -> l.dropLast(4).toDouble() * 0.9
            l.endsWith("rad") -> l.dropLast(3).toDouble() * 180 / PI
            l.endsWith("turn") -> l.dropLast(4).toDouble() * 360
            else -> 0.0
        }
    }
    private fun pk(t: String, u: UnitCtx): Len = when (t) { "left", "top" -> Len.Abs(0.0, 0.0); "center" -> Len.Abs(0.0, 50.0); "right", "bottom" -> Len.Abs(0.0, 100.0); else -> LenParser.parse(t, u) ?: Len.Abs(0.0, 50.0) }
}

private val AREA_ROW = Regex("\"([^\"]*)\"|'([^']*)'")

// sets the hot paths test against, built once
private val SET_STYLEBUILDER_1 = setOf("underline", "overline", "line-through")
private val SET_STYLEBUILDER_2 = setOf("baseline", "sub", "super", "top", "text-top", "middle", "bottom", "text-bottom")
private val SET_STYLEBUILDER_3 = setOf("linear-gradient", "radial-gradient", "conic-gradient")
