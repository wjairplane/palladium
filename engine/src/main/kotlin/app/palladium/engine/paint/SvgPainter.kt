package app.palladium.engine.paint

import app.palladium.engine.css.*
import app.palladium.engine.dom.*
import app.palladium.engine.layout.*
import kotlin.math.*

/** The intrinsic viewport of an SVG image with fixed root dimensions. */
internal fun svgFixedSize(svg: Element): Pair<Double, Double>? {
    val units = UnitCtx(16.0, 16.0, 0.0, 0.0)
    fun dimension(name: String): Double? {
        val value = svg.getAttribute(name) ?: return null
        val len = LenParser.parse(value, units, allowNumberAsPx = true) as? Len.Abs ?: return null
        return len.px.takeIf { len.pct == 0.0 && it > 0.0 && it.isFinite() }
    }
    return (dimension("width") ?: return null) to (dimension("height") ?: return null)
}

/** Renders an <svg> element subtree with its own (SVG-specific) styling rules. */
class SvgPainter(private val measurer: TextMeasurer, private val host: PaintHost, private val baseUrl: String, private val styles: Map<Element, ComputedStyle>? = null) {
    private class St(
        var fill: String = "black", var stroke: String = "none", var strokeWidth: Double = 1.0, var opacity: Double = 1.0,
        var fillOpacity: Double = 1.0, var strokeOpacity: Double = 1.0, var fillRule: String = "nonzero", var cap: String = "butt", var join: String = "miter",
        var dash: DoubleArray? = null, var dashOffset: Double = 0.0, var color: Int = Color.BLACK, var fontSize: Double = 16.0, var fontFamily: List<String> = listOf("sans-serif"),
        var fontWeight: Int = 400, var textAnchor: String = "start", var visibility: String = "visible", var miter: Double = 4.0,
    ) { fun copy() = St(fill, stroke, strokeWidth, 1.0, fillOpacity, strokeOpacity, fillRule, cap, join, dash, dashOffset, color, fontSize, fontFamily, fontWeight, textAnchor, visibility, miter) }

    private lateinit var root: Element
    private var vbW = 0.0; private var vbH = 0.0
    private var depth = 0

    fun paint(g: Gfx, svg: Element, x: Double, y: Double, w: Double, h: Double, imageViewport: Pair<Double, Double>? = null) {
        root = svg
        g.save()
        g.translate(x, y)
        val vb = svg.getAttribute("viewbox")?.let { SvgCache.numbers(it) }
        if (vb != null && vb.size == 4 && vb[2] > 0 && vb[3] > 0) {
            vbW = vb[2]; vbH = vb[3]
            val par = (svg.getAttribute("preserveaspectratio") ?: "xMidYMid meet").trim()
            if (par.startsWith("none")) g.concat(w / vb[2], 0.0, 0.0, h / vb[3], -vb[0] * w / vb[2], -vb[1] * h / vb[3])
            else {
                val slice = par.contains("slice")
                val k = if (slice) max(w / vb[2], h / vb[3]) else min(w / vb[2], h / vb[3])
                val align = par.substringBefore(' ')
                val ax = when { align.contains("xMin") -> 0.0; align.contains("xMax") -> 1.0; else -> 0.5 }
                val ay = when { align.contains("YMin") -> 0.0; align.contains("YMax") -> 1.0; else -> 0.5 }
                val tx = (w - vb[2] * k) * ax; val ty = (h - vb[3] * k) * ay
                g.concat(k, 0.0, 0.0, k, tx - vb[0] * k, ty - vb[1] * k)
            }
        } else if (imageViewport != null) {
            // An external image without a viewBox scales its intrinsic viewport to the concrete image size.
            vbW = imageViewport.first
            vbH = imageViewport.second
            g.concat(w / vbW, 0.0, 0.0, h / vbH, 0.0, 0.0)
        } else { vbW = w; vbH = h }
        val st = St()
        styles?.get(svg)?.let { st.color = it.color; st.fontSize = it.fontSize; st.fontFamily = it.fontFamily }
        applyStyle(svg, st, root = true)
        if (st.opacity < 1) { g.saveLayer(st.opacity); st.opacity = 1.0; children(g, svg, st); g.restore() } else children(g, svg, st)
        g.restore()
    }

    private fun children(g: Gfx, e: Element, st: St) { for (c in e.children) if (c is Element) node(g, c, st) }

    private fun attr(e: Element, n: String): String? = e.attrs[n] ?: e.attrs[n.lowercase()]

    /** [root]: the outermost `<svg>`, whose parent is HTML: what CSS gives it, inherited or not (`span { fill: currentColor }` around an icon), is its starting point. */
    private fun applyStyle(e: Element, st: St, root: Boolean = false) {
        val css = styles?.get(e)?.raw
        val parentCss = (e.parent as? Element)?.let { styles?.get(it)?.raw }
        val inline = attr(e, "style")?.let { SvgCache.style(it) } ?: emptyMap()
        fun v(name: String): String? {
            inline[name]?.let { return it }
            val cssV = css?.get(name)
            val ownCss = cssV != null && cssV != parentCss?.get(name)
            if (ownCss) return cssV
            attr(e, name)?.let { return it }
            if (root && cssV != null && name in ROOT_INHERITED) return cssV
            return null
        }
        styles?.get(e)?.let { st.color = it.color }
        attr(e, "color")?.let { Color.parse(it)?.let { c -> if (c != Color.CURRENT) st.color = c } }
        inline["color"]?.let { Color.parse(it)?.let { c -> if (c != Color.CURRENT) st.color = c } }
        v("fill")?.let { st.fill = it.trim() }
        v("stroke")?.let { st.stroke = it.trim() }
        v("stroke-width")?.let { st.strokeWidth = len(it, diag()) }
        v("opacity")?.let { st.opacity = num(it, 1.0) }
        v("fill-opacity")?.let { st.fillOpacity = num(it, 1.0) }
        v("stroke-opacity")?.let { st.strokeOpacity = num(it, 1.0) }
        v("fill-rule")?.let { st.fillRule = it.trim() }
        v("stroke-linecap")?.let { st.cap = it.trim() }
        v("stroke-linejoin")?.let { st.join = it.trim() }
        v("stroke-miterlimit")?.let { st.miter = it.toDoubleFast() ?: 4.0 }
        v("stroke-dasharray")?.let { d -> st.dash = if (d.trim() == "none") null else d.splitWsComma().mapNotNull { it.trim().removeSuffix("px").toDoubleFast() }.let { l -> if (l.isEmpty() || l.all { it == 0.0 }) null else if (l.size % 2 == 1) (l + l).toDoubleArray() else l.toDoubleArray() } }
        v("stroke-dashoffset")?.let { st.dashOffset = it.removeSuffix("px").toDoubleFast() ?: 0.0 }
        v("font-size")?.let { st.fontSize = len(it, st.fontSize) }
        v("font-family")?.let { st.fontFamily = StyleBuilder.families(it) }
        v("font-weight")?.let { st.fontWeight = when (it.trim()) { "bold" -> 700; "normal" -> 400; else -> it.trim().toIntOrNull() ?: 400 } }
        v("text-anchor")?.let { st.textAnchor = it.trim() }
        v("visibility")?.let { st.visibility = it.trim() }
    }

    private fun num(s: String, def: Double): Double { val t = s.trim(); return if (t.endsWith("%")) (t.dropLast(1).toDoubleFast() ?: def * 100) / 100 else t.toDoubleFast() ?: def }
    private fun diag() = sqrt((vbW * vbW + vbH * vbH) / 2)
    private fun len(s: String?, base: Double): Double {
        if (s == null) return 0.0
        val t = s.trim()
        if (t.endsWith("%")) return (t.dropLast(1).toDoubleFast() ?: 0.0) * base / 100
        return LenParser.parse(t, UnitCtx(16.0, 16.0, vbW, vbH), true)?.resolve(base) ?: t.toDoubleFast() ?: 0.0
    }
    private fun ax(e: Element, n: String, base: Double = vbW) = len(attr(e, n), base)

    private fun node(g: Gfx, e: Element, parent: St) {
        if (depth > 64) return
        val name = e.localName
        if (name in setOf("defs", "title", "desc", "metadata", "style", "script", "lineargradient", "linearGradient", "radialGradient", "radialgradient", "clipPath", "clippath", "mask", "symbol", "marker", "pattern", "filter")) return
        if (attr(e, "display") == "none") return
        styles?.get(e)?.let { if (it.display == "none") return }
        val st = parent.copy()
        applyStyle(e, st)
        if (st.visibility == "hidden" && name != "g") return
        g.save()
        val cs = styles?.get(e)
        // CSS `transform` (a stylesheet or `el.style.transform`, which clocks and spinners set) replaces the transform attribute
        if (cs != null && (cs.transform.isNotEmpty() || cs.translate.isNotEmpty())) cssTransform(g, e, cs) else attr(e, "transform")?.let { applyTransform(g, it) }
        val cp = attr(e, "clip-path")
        if (cp != null && cp.startsWith("url(")) clipFor(cp)?.let { g.clipPath(it) }
        val layer = st.opacity < 1.0
        if (layer) g.saveLayer(st.opacity)
        depth++
        when (name) {
            "g", "a", "switch" -> children(g, e, st)
            "svg" -> {
                val x = ax(e, "x"); val y = ax(e, "y", vbH)
                val w = attr(e, "width")?.let { len(it, vbW) } ?: vbW; val h = attr(e, "height")?.let { len(it, vbH) } ?: vbH
                val saved = root; val sw = vbW; val sh = vbH
                SvgPainter(measurer, host, baseUrl, styles).paint(g, e, x, y, w, h)
                root = saved; vbW = sw; vbH = sh
            }
            "rect" -> {
                val x = ax(e, "x"); val y = ax(e, "y", vbH); val w = ax(e, "width"); val h = ax(e, "height", vbH)
                var rx = attr(e, "rx")?.let { len(it, vbW) }; var ry = attr(e, "ry")?.let { len(it, vbH) }
                if (rx == null) rx = ry; if (ry == null) ry = rx
                val r = DoubleArray(8) { i -> if (i % 2 == 0) min(rx ?: 0.0, w / 2) else min(ry ?: 0.0, h / 2) }
                if (w > 0 && h > 0) shape(g, PathData().rrect(x, y, w, h, r), st, x, y, w, h)
            }
            "circle" -> { val r = len(attr(e, "r"), diag()); if (r > 0) { val cx = ax(e, "cx"); val cy = ax(e, "cy", vbH); shape(g, PathData().ellipse(cx, cy, r, r), st, cx - r, cy - r, 2 * r, 2 * r) } }
            "ellipse" -> { val rx = ax(e, "rx"); val ry = ax(e, "ry", vbH); if (rx > 0 && ry > 0) { val cx = ax(e, "cx"); val cy = ax(e, "cy", vbH); shape(g, PathData().ellipse(cx, cy, rx, ry), st, cx - rx, cy - ry, 2 * rx, 2 * ry) } }
            "line" -> { val p = PathData().moveTo(ax(e, "x1"), ax(e, "y1", vbH)).lineTo(ax(e, "x2"), ax(e, "y2", vbH)); st.fill = "none"; shape(g, p, st, 0.0, 0.0, vbW, vbH) }
            "polyline", "polygon" -> {
                val nums = SvgCache.numbers(attr(e, "points") ?: "")
                if (nums.size >= 4) {
                    val p = PathData().moveTo(nums[0], nums[1])
                    var i = 2; while (i + 1 < nums.size) { p.lineTo(nums[i], nums[i + 1]); i += 2 }
                    if (name == "polygon") p.close()
                    var minX = Double.MAX_VALUE; var minY = Double.MAX_VALUE
                    for (k in nums.indices) if (k % 2 == 0) minX = min(minX, nums[k]) else minY = min(minY, nums[k])
                    shape(g, p, st, minX, minY, 1.0, 1.0)
                }
            }
            "path" -> { val d = attr(e, "d"); if (d != null) { val cp = SvgCache.path(d); val bb = cp.bounds; shape(g, cp.copy(), st, bb[0], bb[1], bb[2] - bb[0], bb[3] - bb[1]) } }
            "use" -> {
                val href = attr(e, "href") ?: attr(e, "xlink:href")
                val target = href?.takeIf { it.startsWith("#") }?.let { findById(it.substring(1)) }
                if (target != null) {
                    g.translate(ax(e, "x"), ax(e, "y", vbH))
                    if (target.localName == "symbol") {
                        val vb = target.getAttribute("viewbox")?.let { SvgCache.numbers(it) }
                        val w = attr(e, "width")?.let { len(it, vbW) } ?: vb?.getOrNull(2) ?: vbW; val h = attr(e, "height")?.let { len(it, vbH) } ?: vb?.getOrNull(3) ?: vbH
                        if (vb != null && vb.size == 4 && vb[2] > 0 && vb[3] > 0) { val k = min(w / vb[2], h / vb[3]); g.concat(k, 0.0, 0.0, k, (w - vb[2] * k) / 2 - vb[0] * k, (h - vb[3] * k) / 2 - vb[1] * k) }
                        val st2 = st.copy(); applyStyle(target, st2); children(g, target, st2)
                    } else node(g, target, st)
                }
            }
            "text" -> text(g, e, st)
            "image" -> {
                val href = attr(e, "href") ?: attr(e, "xlink:href")
                val img = href?.let { host.image(UrlUtil.resolve(baseUrl, it)) }
                if (img != null) { val sz = g.imageSize(img); if (sz != null) g.drawImage(img, 0.0, 0.0, sz.first, sz.second, ax(e, "x"), ax(e, "y", vbH), attr(e, "width")?.let { len(it, vbW) } ?: sz.first, attr(e, "height")?.let { len(it, vbH) } ?: sz.second) }
            }
            "foreignObject", "foreignobject" -> {}
            else -> children(g, e, st)
        }
        depth--
        if (layer) g.restore()
        g.restore()
    }

    private val ids = HashMap<String, Element?>()
    private fun findById(id: String): Element? = if (ids.containsKey(id)) ids[id] else findByIdNow(id).also { ids[id] = it }
    private fun findByIdNow(id: String): Element? {
        var r: Node = root
        while (r.parent != null) r = r.parent!!
        val top = r as? Element ?: (r as? Document)?.documentElement ?: root
        if (top.id == id) return top
        return top.descendants().firstOrNull { it.id == id }
    }

    private fun paintFor(spec: String, opacity: Double, color: Int, bx: Double, by: Double, bw: Double, bh: Double): Paint? {
        val t = spec.trim()
        if (t == "none" || t.isEmpty()) return null
        if (t.startsWith("url(")) {
            val id = t.substring(t.indexOf('#') + 1, t.indexOf(')')).trim().trim('"', '\'')
            val ge = findById(id) ?: return fallbackPaint(t, opacity, color)
            return gradient(ge, opacity, bx, by, bw, bh) ?: fallbackPaint(t, opacity, color)
        }
        val c = if (t.equals("currentcolor", true)) color else Color.parse(t) ?: return null
        val cc = if (c == Color.CURRENT) color else c
        return Paint.Solid(Color.withAlpha(cc, opacity))
    }
    private fun fallbackPaint(t: String, opacity: Double, color: Int): Paint? {
        val fb = t.substringAfter(')').trim()
        if (fb.isEmpty() || fb == "none") return null
        return Color.parse(fb)?.let { Paint.Solid(Color.withAlpha(if (it == Color.CURRENT) color else it, opacity)) }
    }

    private fun gradient(ge0: Element, opacity: Double, bx: Double, by: Double, bw: Double, bh: Double): Paint? {
        // follow href chain for stops/attributes
        val chain = ArrayList<Element>(); var cur: Element? = ge0
        while (cur != null && chain.size < 8) { chain.add(cur); val h = attr(cur, "href") ?: attr(cur, "xlink:href"); cur = h?.takeIf { it.startsWith("#") }?.let { findById(it.substring(1)) } }
        fun a(n: String): String? = chain.firstNotNullOfOrNull { attr(it, n) }
        val stopsEl = chain.firstOrNull { el -> el.childElements.any { it.localName == "stop" } }?.childElements?.filter { it.localName == "stop" } ?: return null
        val offs = ArrayList<Double>(); val cols = ArrayList<Int>()
        var last = 0.0
        for (s in stopsEl) {
            val inline = attr(s, "style")?.let { SvgCache.style(it) } ?: emptyMap()
            val css = styles?.get(s)?.raw
            val o = (attr(s, "offset") ?: "0").let { num(it, 0.0) }.coerceIn(0.0, 1.0).coerceAtLeast(last); last = o
            val c = (inline["stop-color"] ?: css?.get("stop-color") ?: attr(s, "stop-color") ?: "black").let { Color.parse(it) ?: Color.BLACK }
            val so = (inline["stop-opacity"] ?: css?.get("stop-opacity") ?: attr(s, "stop-opacity"))?.let { num(it, 1.0) } ?: 1.0
            offs.add(o); cols.add(Color.withAlpha(c, so * opacity))
        }
        if (offs.isEmpty()) return null
        if (offs.size == 1) { return Paint.Solid(cols[0]) }
        val userSpace = a("gradientUnits") == "userSpaceOnUse" || a("gradientunits") == "userSpaceOnUse"
        fun cX(v: String?, def: Double) = if (v == null) (if (userSpace) def * vbW else def) else if (userSpace) len(v, vbW) else num(v, def)
        fun cY(v: String?, def: Double) = if (v == null) (if (userSpace) def * vbH else def) else if (userSpace) len(v, vbH) else num(v, def)
        fun mapX(x: Double) = if (userSpace) x else bx + x * bw
        fun mapY(y: Double) = if (userSpace) y else by + y * bh
        val spread = a("spreadMethod") ?: a("spreadmethod")
        return if (ge0.localName.lowercase() == "lineargradient") {
            Paint.Linear(mapX(cX(a("x1"), 0.0)), mapY(cY(a("y1"), 0.0)), mapX(cX(a("x2"), 1.0)), mapY(cY(a("y2"), 0.0)), offs.toDoubleArray(), cols.toIntArray(), spread == "repeat")
        } else {
            val cx = mapX(cX(a("cx"), 0.5)); val cy = mapY(cY(a("cy"), 0.5))
            val r = a("r").let { if (it == null) 0.5 else if (userSpace) len(it, diag()) else num(it, 0.5) }
            val rx = if (userSpace) r else r * bw; val ry = if (userSpace) r else r * bh
            Paint.Radial(cx, cy, max(rx, 0.001), max(ry, 0.001), offs.toDoubleArray(), cols.toIntArray(), spread == "repeat")
        }
    }

    private fun shape(g: Gfx, p: PathData, st: St, bx: Double, by: Double, bw: Double, bh: Double) {
        if (st.visibility == "hidden") return
        p.evenOdd = st.fillRule == "evenodd"
        paintFor(st.fill, st.fillOpacity, st.color, bx, by, bw, bh)?.let { g.fillPath(p, it) }
        if (st.strokeWidth > 0) paintFor(st.stroke, st.strokeOpacity, st.color, bx, by, bw, bh)?.let { g.strokePath(p, it, Stroke(st.strokeWidth, st.cap, st.join, st.dash, st.dashOffset, st.miter)) }
    }

    private fun clipFor(ref: String): PathData? {
        val id = ref.substring(ref.indexOf('#') + 1, ref.indexOf(')')).trim()
        val cp = findById(id) ?: return null
        val out = PathData()
        for (c in cp.childElements) {
            val p = when (c.localName) {
                "rect" -> PathData().rect(ax(c, "x"), ax(c, "y", vbH), ax(c, "width"), ax(c, "height", vbH))
                "circle" -> { val r = len(attr(c, "r"), diag()); PathData().ellipse(ax(c, "cx"), ax(c, "cy", vbH), r, r) }
                "ellipse" -> PathData().ellipse(ax(c, "cx"), ax(c, "cy", vbH), ax(c, "rx"), ax(c, "ry", vbH))
                "path" -> attr(c, "d")?.let { SvgCache.path(it).copy() }
                "polygon" -> { val n = SvgCache.numbers(attr(c, "points") ?: ""); if (n.size >= 4) { val pp = PathData().moveTo(n[0], n[1]); var i = 2; while (i + 1 < n.size) { pp.lineTo(n[i], n[i + 1]); i += 2 }; pp.close() } else null }
                else -> null
            }
            if (p != null) out.ops.addAll(p.ops)
        }
        return if (out.isEmpty()) null else out
    }

    private fun text(g: Gfx, e: Element, st: St) {
        var x = attr(e, "x")?.splitWsComma()?.firstOrNull()?.let { len(it, vbW) } ?: 0.0
        var y = attr(e, "y")?.splitWsComma()?.firstOrNull()?.let { len(it, vbH) } ?: 0.0
        x += attr(e, "dx")?.let { len(it, vbW) } ?: 0.0; y += attr(e, "dy")?.let { len(it, vbH) } ?: 0.0
        fun run(node: Node, s: St) {
            when (node) {
                is Text -> {
                    val t = node.data.collapseWs().let { if (node.previousSibling == null) it.trimStart() else it }.let { if (node.nextSibling == null) it.trimEnd() else it }
                    if (t.isEmpty()) return
                    val font = FontSpec(s.fontFamily, s.fontSize, s.fontWeight, false)
                    val w = measurer.width(t, font)
                    val dx = when (s.textAnchor) { "middle" -> -w / 2; "end" -> -w; else -> 0.0 }
                    val fill = paintFor(s.fill, s.fillOpacity, s.color, x, y - s.fontSize, w, s.fontSize)
                    if (fill is Paint.Solid) g.drawText(t, x + dx, y, font, fill.color) else if (fill != null) g.drawText(t, x + dx, y, font, s.color)
                    x += w
                }
                is Element -> {
                    if (node.localName != "tspan" && node.localName != "textPath" && node.localName != "a") return
                    val s2 = s.copy(); applyStyle(node, s2)
                    attr(node, "x")?.let { x = len(it.splitWsComma().first(), vbW) }
                    attr(node, "y")?.let { y = len(it.splitWsComma().first(), vbH) }
                    attr(node, "dx")?.let { x += len(it, vbW) }; attr(node, "dy")?.let { y += len(it, vbH) }
                    for (c in node.children) run(c, s2)
                }
                else -> {}
            }
        }
        for (c in e.children) run(c, st)
    }

    /**
     * CSS transforms on an SVG element, which has no CSS box: the origin is relative to the reference box, `transform-box` (view-box by default:
     * the viewBox; fill-box and content-box: the shape's bounding box; stroke-box and border-box: that grown by half the stroke width), and
     * without a `transform-origin` it is the reference box's top left (`0 0`, not the 50% 50% of HTML boxes). 3D functions act as their 2D parts.
     */
    private fun cssTransform(g: Gfx, e: Element, cs: ComputedStyle) {
        val raw = cs.raw
        val kind = raw["transform-box"]?.trim() ?: "view-box"
        var bx = 0.0; var by = 0.0; var bw = vbW; var bh = vbH
        if (kind != "view-box") bboxOf(e, 0)?.let { b ->
            val grow = if (kind == "stroke-box" || kind == "border-box") (attr(e, "stroke-width")?.let { len(it, diag()) } ?: raw["stroke-width"]?.let { len(it, diag()) } ?: 1.0) / 2 else 0.0
            bx = b[0] - grow; by = b[1] - grow; bw = b[2] - b[0] + 2 * grow; bh = b[3] - b[1] + 2 * grow
        } ?: run { bw = 0.0; bh = 0.0 }
        val hasOrigin = raw.containsKey("transform-origin")
        val ox = bx + if (hasOrigin) cs.transformOriginX.resolve(bw) else 0.0
        val oy = by + if (hasOrigin) cs.transformOriginY.resolve(bh) else 0.0
        val m = cssTransformMatrix(cs, bw, bh, ox, oy)
        g.concat(m[0], m[1], m[2], m[3], m[4], m[5])
    }

    /** The shape's own bounding box as [minX, minY, maxX, maxY] in its user space (its children's, united, for a group; their own transforms aren't applied); null if it draws nothing measurable. */
    private fun bboxOf(e: Element, depth: Int): DoubleArray? {
        if (depth > 16) return null
        return when (e.localName) {
            "path" -> attr(e, "d")?.let { SvgCache.path(it).bounds.copyOf() }
            "rect" -> { val x = ax(e, "x"); val y = ax(e, "y", vbH); doubleArrayOf(x, y, x + ax(e, "width"), y + ax(e, "height", vbH)) }
            "circle" -> { val r = len(attr(e, "r"), diag()); val cx = ax(e, "cx"); val cy = ax(e, "cy", vbH); doubleArrayOf(cx - r, cy - r, cx + r, cy + r) }
            "ellipse" -> { val rx = ax(e, "rx"); val ry = ax(e, "ry", vbH); val cx = ax(e, "cx"); val cy = ax(e, "cy", vbH); doubleArrayOf(cx - rx, cy - ry, cx + rx, cy + ry) }
            "line" -> { val x1 = ax(e, "x1"); val y1 = ax(e, "y1", vbH); val x2 = ax(e, "x2"); val y2 = ax(e, "y2", vbH); doubleArrayOf(min(x1, x2), min(y1, y2), max(x1, x2), max(y1, y2)) }
            "polyline", "polygon" -> SvgCache.numbers(attr(e, "points") ?: "").let { n ->
                if (n.size < 2) null else { var x0 = n[0]; var y0 = n[1]; var x1 = n[0]; var y1 = n[1]; var i = 0; while (i + 1 < n.size) { x0 = min(x0, n[i]); x1 = max(x1, n[i]); y0 = min(y0, n[i + 1]); y1 = max(y1, n[i + 1]); i += 2 }; doubleArrayOf(x0, y0, x1, y1) }
            }
            "g", "a", "svg", "switch" -> {
                var r: DoubleArray? = null
                for (c in e.children) if (c is Element) bboxOf(c, depth + 1)?.let { b -> r = r?.let { u -> doubleArrayOf(min(u[0], b[0]), min(u[1], b[1]), max(u[2], b[2]), max(u[3], b[3])) } ?: b }
                r
            }
            else -> null
        }
    }

    private fun applyTransform(g: Gfx, t: String) {
        for ((fn, a) in SvgCache.transform(t)) {
            when (fn) {
                "translate" -> g.translate(a.getOrElse(0) { 0.0 }, a.getOrElse(1) { 0.0 })
                "scale" -> { val sx = a.getOrElse(0) { 1.0 }; g.concat(sx, 0.0, 0.0, a.getOrElse(1) { sx }, 0.0, 0.0) }
                "rotate" -> {
                    val r = Math.toRadians(a.getOrElse(0) { 0.0 }); val cx = a.getOrElse(1) { 0.0 }; val cy = a.getOrElse(2) { 0.0 }
                    g.translate(cx, cy); g.concat(cos(r), sin(r), -sin(r), cos(r), 0.0, 0.0); g.translate(-cx, -cy)
                }
                "skewX" -> g.concat(1.0, 0.0, tan(Math.toRadians(a.getOrElse(0) { 0.0 })), 1.0, 0.0, 0.0)
                "skewY" -> g.concat(1.0, tan(Math.toRadians(a.getOrElse(0) { 0.0 })), 0.0, 1.0, 0.0, 0.0)
                "matrix" -> if (a.size == 6) g.concat(a[0], a[1], a[2], a[3], a[4], a[5])
            }
        }
    }

    companion object {
        private val ROOT_INHERITED = setOf("fill", "stroke", "stroke-width", "fill-opacity", "stroke-opacity", "fill-rule", "stroke-linecap", "stroke-linejoin", "stroke-dasharray", "stroke-dashoffset", "stroke-miterlimit")
        /** Parse SVG path data. */
        fun parsePath(d: String): PathData {
            val p = PathData()
            var i = 0
            var cx = 0.0; var cy = 0.0; var sx = 0.0; var sy = 0.0
            var lastCtrlX = 0.0; var lastCtrlY = 0.0; var lastCmd = ' '
            var cmd = ' '
            fun skip() { while (i < d.length && (d[i].isWhitespace() || d[i] == ',')) i++ }
            fun number(): Double? {
                skip()
                if (i >= d.length) return null
                val st = i
                if (d[i] == '+' || d[i] == '-') i++
                var dot = false
                while (i < d.length && (d[i].isDigit() || (d[i] == '.' && !dot))) { if (d[i] == '.') dot = true; i++ }
                if (i < d.length && (d[i] == 'e' || d[i] == 'E')) { i++; if (i < d.length && (d[i] == '+' || d[i] == '-')) i++; while (i < d.length && d[i].isDigit()) i++ }
                if (i == st) return null
                return d.substring(st, i).toDoubleFast()
            }
            fun flag(): Boolean? { skip(); if (i >= d.length) return null; val c = d[i]; if (c == '0' || c == '1') { i++; return c == '1' }; return null }
            var guard = 0
            while (i < d.length && guard++ < 1_000_000) {
                skip()
                if (i >= d.length) break
                val c = d[i]
                if (c.isLetter()) { cmd = c; i++ } else if (cmd == ' ') break
                val rel = cmd.isLowerCase()
                when (cmd.uppercaseChar()) {
                    'M' -> { val x = number() ?: break; val y = number() ?: break; cx = if (rel) cx + x else x; cy = if (rel) cy + y else y; sx = cx; sy = cy; p.moveTo(cx, cy); cmd = if (rel) 'l' else 'L' }
                    'L' -> { val x = number() ?: break; val y = number() ?: break; cx = if (rel) cx + x else x; cy = if (rel) cy + y else y; p.lineTo(cx, cy) }
                    'H' -> { val x = number() ?: break; cx = if (rel) cx + x else x; p.lineTo(cx, cy) }
                    'V' -> { val y = number() ?: break; cy = if (rel) cy + y else y; p.lineTo(cx, cy) }
                    'C' -> { val a = DoubleArray(6) { number() ?: Double.NaN }; if (a.any { it.isNaN() }) break
                        val ox = if (rel) cx else 0.0; val oy = if (rel) cy else 0.0
                        p.cubicTo(ox + a[0], oy + a[1], ox + a[2], oy + a[3], ox + a[4], oy + a[5]); lastCtrlX = ox + a[2]; lastCtrlY = oy + a[3]; cx = ox + a[4]; cy = oy + a[5] }
                    'S' -> { val a = DoubleArray(4) { number() ?: Double.NaN }; if (a.any { it.isNaN() }) break
                        val ox = if (rel) cx else 0.0; val oy = if (rel) cy else 0.0
                        val (c1x, c1y) = if (lastCmd.uppercaseChar() in "CS") (2 * cx - lastCtrlX) to (2 * cy - lastCtrlY) else cx to cy
                        p.cubicTo(c1x, c1y, ox + a[0], oy + a[1], ox + a[2], oy + a[3]); lastCtrlX = ox + a[0]; lastCtrlY = oy + a[1]; cx = ox + a[2]; cy = oy + a[3] }
                    'Q' -> { val a = DoubleArray(4) { number() ?: Double.NaN }; if (a.any { it.isNaN() }) break
                        val ox = if (rel) cx else 0.0; val oy = if (rel) cy else 0.0
                        p.quadTo(ox + a[0], oy + a[1], ox + a[2], oy + a[3]); lastCtrlX = ox + a[0]; lastCtrlY = oy + a[1]; cx = ox + a[2]; cy = oy + a[3] }
                    'T' -> { val a = DoubleArray(2) { number() ?: Double.NaN }; if (a.any { it.isNaN() }) break
                        val ox = if (rel) cx else 0.0; val oy = if (rel) cy else 0.0
                        val (c1x, c1y) = if (lastCmd.uppercaseChar() in "QT") (2 * cx - lastCtrlX) to (2 * cy - lastCtrlY) else cx to cy
                        p.quadTo(c1x, c1y, ox + a[0], oy + a[1]); lastCtrlX = c1x; lastCtrlY = c1y; cx = ox + a[0]; cy = oy + a[1] }
                    'A' -> {
                        val rx = number() ?: break; val ry = number() ?: break; val rot = number() ?: break
                        val large = flag() ?: break; val sweep = flag() ?: break
                        val x = number() ?: break; val y = number() ?: break
                        val tx = if (rel) cx + x else x; val ty = if (rel) cy + y else y
                        p.arcTo(cx, cy, rx, ry, rot, large, sweep, tx, ty); cx = tx; cy = ty
                    }
                    'Z' -> { p.close(); cx = sx; cy = sy }
                    else -> { i++ }
                }
                lastCmd = cmd
                if (cmd.uppercaseChar() == 'Z') cmd = ' '
            }
            return p
        }
    }
}

private fun String.splitWsComma() = app.palladium.engine.css.Scan.splitWsComma(this)
private fun String.collapseWs() = app.palladium.engine.css.Scan.collapseWs(this)
private val SVG_FN = Regex("([a-zA-Z]+)\\s*\\(([^)]*)\\)")

/**
 * What the SVG painter works out from attribute strings, kept by the string itself (so it is parsed again only when the attribute changed,
 * and the same path text used by many icons is parsed once). Bounded: each table is emptied when it reaches [MAX] entries, and strings over
 * [MAX_CHARS] are not kept; [app.palladium.engine.page.Memory.dropShared] empties them too.
 */
object SvgCache {
    private const val MAX = 2048
    /** One string longer than this is parsed every time, and a table holds at most [MAX_TOTAL] characters of keys (the parsed form is a few times larger). */
    private const val MAX_CHARS = 100_000
    private const val MAX_TOTAL = 1_000_000L
    class ParsedPath(val ops: List<PathData.Op>, val bounds: DoubleArray) {
        /** A path of one's own to hand to the Gfx (the painter sets its fill rule). */
        fun copy() = PathData().also { it.ops.addAll(ops) }
    }
    private val paths = java.util.concurrent.ConcurrentHashMap<String, ParsedPath>()
    private val numbers = java.util.concurrent.ConcurrentHashMap<String, DoubleArray>()
    private val transforms = java.util.concurrent.ConcurrentHashMap<String, List<Pair<String, DoubleArray>>>()
    private val styles = java.util.concurrent.ConcurrentHashMap<String, Map<String, String>>()

    private val totals = java.util.IdentityHashMap<Any, Long>()
    @Synchronized private fun room(m: java.util.concurrent.ConcurrentHashMap<*, *>, add: Int): Boolean {
        val t = (totals[m] ?: 0L) + add
        if (m.size >= MAX || t > MAX_TOTAL) { m.clear(); totals[m] = add.toLong() } else totals[m] = t
        return true
    }
    private fun <T : Any> get(m: java.util.concurrent.ConcurrentHashMap<String, T>, k: String, make: () -> T): T {
        if (k.length > MAX_CHARS) return make()
        m[k]?.let { return it }
        val v = make()
        room(m, k.length)
        m[k] = v
        return v
    }
    fun path(d: String): ParsedPath = get(paths, d) { val p = SvgPainter.parsePath(d); ParsedPath(ArrayList(p.ops), bounds(p)) }
    /** The numbers in a list separated by white space and commas (`points`, `viewBox`); items that aren't numbers are left out. */
    fun numbers(s: String): DoubleArray = get(numbers, s) { Scan.splitWsComma(s.trim()).mapNotNull { it.toDoubleFast() }.toDoubleArray() }
    /** `transform="translate(1 2) rotate(30)"`: function names with their numbers, in order. */
    fun transform(t: String): List<Pair<String, DoubleArray>> = get(transforms, t) { SVG_FN.findAll(t).map { m -> m.groupValues[1] to Scan.splitWsComma(m.groupValues[2].trim()).mapNotNull { it.toDoubleFast() }.toDoubleArray() }.toList() }
    fun style(s: String): Map<String, String> = get(styles, s) { CssParser.parseDeclarations(s).associate { d -> d.prop to d.value } }
    @Synchronized fun clear() { paths.clear(); numbers.clear(); transforms.clear(); styles.clear(); totals.clear() }

    private fun bounds(p: PathData): DoubleArray {
        var x0 = Double.MAX_VALUE; var y0 = Double.MAX_VALUE; var x1 = -Double.MAX_VALUE; var y1 = -Double.MAX_VALUE
        fun add(x: Double, y: Double) { x0 = min(x0, x); y0 = min(y0, y); x1 = max(x1, x); y1 = max(y1, y) }
        for (o in p.ops) when (o) { is PathData.Op.Move -> add(o.x, o.y); is PathData.Op.Line -> add(o.x, o.y); is PathData.Op.Quad -> { add(o.x1, o.y1); add(o.x, o.y) }; is PathData.Op.Cubic -> { add(o.x1, o.y1); add(o.x2, o.y2); add(o.x, o.y) }; else -> {} }
        if (x0 > x1) return doubleArrayOf(0.0, 0.0, 1.0, 1.0)
        return doubleArrayOf(x0, y0, x1, y1)
    }
}
