package app.palladium.engine.paint

import app.palladium.engine.css.*
import app.palladium.engine.dom.*
import app.palladium.engine.layout.*
import app.palladium.engine.media.MediaControlTarget
import app.palladium.engine.media.MediaControls
import app.palladium.engine.media.MediaElementState
import app.palladium.engine.media.VideoFrame
import kotlin.math.*

class Highlight(val node: Node, val start: Int, val end: Int, val color: Int)

class PaintOptions(
    var scrollX: Double = 0.0, var scrollY: Double = 0.0,
    var viewportW: Double = 800.0, var viewportH: Double = 600.0,
    var focus: Element? = null, var caretOn: Boolean = true,
    var highlights: List<Highlight> = emptyList(),
    var darkMode: Boolean = false,
    /** the host shows a native editor over the focused text control, so don't paint the control's own text, caret and ring */
    var hideFocusedControl: Boolean = false,
    /** A frame's document paints no white canvas of its own: what its page does not cover shows what is behind the frame. */
    var transparent: Boolean = false,
)

/** Host-provided rendering of special content. */
interface PaintHost {
    fun image(url: String): Any? = null
    fun canvas(e: Element): Any? = null
    /** Paints (or, for a hit-testing [Gfx], hit-tests) the document of the `<iframe>`/`<object>` [e]; [g]'s origin is the content box, [w] x [h] its size. */
    fun paintFrame(e: Element, g: Gfx, w: Double, h: Double, opts: PaintOptions) {}
    fun svgImage(url: String): Element? = null
    /** The playback state of the `<video>`/`<audio>` [e] (made when [create]); null where the page has no media support. */
    fun media(e: Element, create: Boolean): app.palladium.engine.media.MediaElementState? = null
}

class Painter(private val tree: RenderTree, private val measurer: TextMeasurer, private val host: PaintHost, val opts: PaintOptions) {
    private val decoCache = java.util.IdentityHashMap<TextBox, List<Pair<String, Int>>>()
    // viewport culling: accumulated translation (document space) and transform nesting depth
    private var offX = 0.0; private var offY = 0.0; private var noCull = 0
    var cullMargin = 400.0
    /**
     * Hit testing only: nothing that cannot change which box is under ([hitX], [hitY]) (viewport coordinates) is done: no backgrounds, borders,
     * shadows, text, images, SVG, filters, masks, outlines or scrollbars, and lines that do not reach the point are skipped. Geometry, clips,
     * transforms, z-order and `visibility` are exactly what painting does, so the answer is the same as with a full paint.
     */
    var hitOnly = false
    var hitX = 0.0; var hitY = 0.0
    private fun lineReaches(top: Double, bottom: Double): Boolean {
        if (!hitOnly || noCull > 0) return visibleY(top, bottom)
        val y = opts.scrollY + hitY
        return bottom >= y && top <= y && visibleY(top, bottom)
    }
    private fun visibleY(top: Double, bottom: Double): Boolean {
        if (noCull > 0) return true
        val vt = opts.scrollY - cullMargin; val vb = opts.scrollY + opts.viewportH + cullMargin
        return bottom >= vt && top <= vb
    }
    private inline fun <T> shifted(dx: Double, dy: Double, f: () -> T): T { offX += dx; offY += dy; try { return f() } finally { offX -= dx; offY -= dy } }
    private var rootBgFromBody = false
    private companion object { const val ALL = 0; const val DECORATIONS = 1; const val CONTENTS = 2 }

    fun paint(g: Gfx) {
        val root = tree.root ?: return
        g.save()
        g.translate(-opts.scrollX, -opts.scrollY)
        // canvas background
        val rootStyle = root.style
        var bgColor = rootStyle.backgroundColor
        // a frame's canvas is transparent: the UA's white `canvas` background of the root is not painted, and a body's background still propagates to the canvas
        if (opts.transparent && bgColor == Color.WHITE && rootStyle.backgrounds.isEmpty()) bgColor = Color.TRANSPARENT
        var bgBox: Box = root
        if (bgColor == Color.TRANSPARENT && rootStyle.backgrounds.isEmpty()) {
            val body = root.children.firstOrNull { (it.element)?.isHtml("body") == true }
            if (body != null) { bgColor = body.style.backgroundColor; bgBox = body; rootBgFromBody = true }
        }
        val canvasW = max(opts.viewportW, root.scrollW); val canvasH = max(opts.viewportH, root.scrollH)
        if (!hitOnly && !opts.transparent) g.fillRect(opts.scrollX - 0.0, opts.scrollY, opts.viewportW, opts.viewportH, if (opts.darkMode) 0xFF121212.toInt() else Color.WHITE)
        if (!hitOnly && bgColor != Color.TRANSPARENT) g.fillRect(0.0, 0.0, canvasW, canvasH, bgColor)
        if (!hitOnly && bgBox.style.backgrounds.isNotEmpty()) paintBgImages(g, bgBox.style, 0.0, 0.0, canvasW, canvasH, 0.0, 0.0, canvasW, canvasH, null, bgBox)
        g.hitArea(0.0, 0.0, canvasW, canvasH, root.element)
        paintStackingContext(g, root, isRoot = true)
        g.restore()
    }

    // ------------------------------------------------------------------ stacking
    private fun createsSC(b: Box): Boolean {
        val s = b.style
        return (s.position != "static" && s.zIndex != null) || s.position == "fixed" || s.masks.isNotEmpty() || s.position == "sticky" || s.opacity < 1.0 || s.transform.isNotEmpty() || s.translate.isNotEmpty() || s.filter != "none" ||
            s.isolation == "isolate" || s.mixBlendMode != "normal" || s.clipPath != "none" || s.willChange.contains("transform") || s.willChange.contains("opacity") ||
            ((b.parent as? BlockBox)?.kind.let { it == Kind.FLEX || it == Kind.GRID } && s.zIndex != null)
    }
    private fun isLayer(b: Box) = b.style.position != "static" || createsSC(b)

    private class Layer(val box: Box, val ox: Double, val oy: Double, val clips: List<DoubleArray>, val order: Int)

    /** A stacking context's layers in paint order. Valid while the scroll offsets of the scrollers it passed through are what [scrolls] says. */
    private class Layers(val neg: List<Layer>, val zero: List<Layer>, val pos: List<Layer>, val scrollers: Array<Element>, val scrolls: DoubleArray) {
        fun current(): Boolean { for (i in scrollers.indices) if (scrollers[i].scrollLeft != scrolls[2 * i] || scrollers[i].scrollTop != scrolls[2 * i + 1]) return false; return true }
    }

    /** Walking a whole stacking context's boxes is the costliest part of a frame and a hit test, and its result only changes with a layout or a scroll of an inner scroller: kept per tree. */
    private fun layersOf(sc: Box): Layers {
        (tree.paintCache[sc] as? Layers)?.let { if (it.current()) return it }
        val els = ArrayList<Element>()
        val layers = collectLayers(sc, els)
        val neg = layers.filter { createsSC(it.box) && (it.box.style.zIndex ?: 0) < 0 }.sortedWith(compareBy({ it.box.style.zIndex ?: 0 }, { it.order }))
        val zero = layers.filter { !(createsSC(it.box) && (it.box.style.zIndex ?: 0) != 0) }.sortedBy { it.order }
        val pos = layers.filter { createsSC(it.box) && (it.box.style.zIndex ?: 0) > 0 }.sortedWith(compareBy({ it.box.style.zIndex ?: 0 }, { it.order }))
        val r = Layers(neg, zero, pos, els.toTypedArray(), DoubleArray(els.size * 2) { if (it % 2 == 0) els[it / 2].scrollLeft else els[it / 2].scrollTop })
        tree.paintCache[sc] = r
        return r
    }

    private fun collectLayers(sc: Box, scrollEls: MutableList<Element>): List<Layer> {
        val out = ArrayList<Layer>()
        var order = 0
        // walk children of sc; offsets relative to sc border-box origin
        fun walk(b: Box, ox: Double, oy: Double, clips: List<DoubleArray>, scrollers: List<Pair<Box, DoubleArray>>) {
            // b's children are positioned at ox + childOffset
            val cx = ox + b.childOffsetX; val cy = oy + b.childOffsetY
            val kids = ArrayList<Box>(b.children)
            if (b is BlockBox && b.lines.isNotEmpty()) {
                val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Box, Boolean>()); seen.addAll(kids)
                for (l in b.lines) for (f in l.fragments) if (f is AtomicFragment && seen.add(f.box)) kids.add(f.box)
            }
            for (c in kids) {
                if (isLayer(c)) {
                    // clips from ancestors apply unless the box escapes them via its containing block
                    val useClips = if (c.style.position == "fixed") emptyList() else if (c.style.position == "absolute") filterClipsFor(c, clips, scrollers) else clips
                    val (adx, ady) = scrollAdjust(c, scrollers)
                    out.add(Layer(c, cx + adx, cy + ady, useClips, order++))
                    if (!createsSC(c)) {
                        // a positioned box with overflow clipping (a carousel's `position: relative; overflow: hidden`) clips the layers inside it, too
                        var nClips = useClips; var nScrollers = scrollers; var sx = 0.0; var sy = 0.0
                        if (c is BlockBox && c.style.clipsOverflow) {
                            val el = c.element
                            if (el != null) scrollEls.add(el)
                            sx = el?.scrollLeft ?: 0.0; sy = el?.scrollTop ?: 0.0
                            val rect = doubleArrayOf(cx + adx + c.x + c.relX + c.bl, cy + ady + c.y + c.relY + c.bt, c.w - c.bl - c.br, c.h - c.bt - c.bb)
                            nClips = useClips + listOf(rect); nScrollers = scrollers + listOf(c to doubleArrayOf(sx, sy, rect[0], rect[1], rect[2], rect[3]))
                        }
                        walk(c, cx + c.x + c.relX + adx - sx, cy + c.y + c.relY + ady - sy, nClips, nScrollers)
                    }
                    continue
                }
                if (c is BlockBox && c.style.clipsOverflow) {
                    val el = c.element
                    if (el != null) scrollEls.add(el)
                    val ssx = el?.scrollLeft ?: 0.0; val ssy = el?.scrollTop ?: 0.0
                    val rect = doubleArrayOf(cx + c.x + c.relX + c.bl, cy + c.y + c.relY + c.bt, c.w - c.bl - c.br, c.h - c.bt - c.bb)
                    walk(c, cx + c.x + c.relX - ssx, cy + c.y + c.relY - ssy, clips + listOf(rect), scrollers + listOf(c to doubleArrayOf(ssx, ssy, rect[0], rect[1], rect[2], rect[3])))
                } else walk(c, cx + c.x + c.relX, cy + c.y + c.relY, clips, scrollers)
            }
        }
        // the stacking context's own overflow clip applies to its layers too (they are painted outside its contents), except those whose containing block is outside it
        if (sc is BlockBox && sc.style.clipsOverflow && sc.parent != null) {
            val rect = doubleArrayOf(sc.bl, sc.bt, sc.w - sc.bl - sc.br, sc.h - sc.bt - sc.bb)
            walk(sc, 0.0, 0.0, listOf(rect), listOf(sc to doubleArrayOf(0.0, 0.0, rect[0], rect[1], rect[2], rect[3])))
        } else walk(sc, 0.0, 0.0, emptyList(), emptyList())
        return out
    }
    private fun filterClipsFor(c: Box, clips: List<DoubleArray>, scrollers: List<Pair<Box, DoubleArray>>): List<DoubleArray> {
        // keep clip of scroller A only if c's containing block is A or a descendant of A
        val cb = c.containingBlock ?: return emptyList()
        return scrollers.filter { (a, _) -> isAncestorOrSelf(a, cb) }.map { (_, r) -> doubleArrayOf(r[2], r[3], r[4], r[5]) }
    }
    private fun scrollAdjust(c: Box, scrollers: List<Pair<Box, DoubleArray>>): Pair<Double, Double> {
        if (c.style.position != "absolute" && c.style.position != "fixed") return 0.0 to 0.0
        // abspos boxes whose CB is outside a scroller should not be scrolled by it: undo
        val cb = c.containingBlock
        var dx = 0.0; var dy = 0.0
        for ((a, r) in scrollers) if (cb == null || !isAncestorOrSelf(a, cb)) { dx += r[0]; dy += r[1] }
        return dx to dy
    }
    /** An outer box shadow is only seen outside the border box (CSS Backgrounds 3: it is clipped inside it): `box-shadow: -2px 0 0 #000` on a link is a bar at its left edge, not a black box behind it. */
    private fun outerShadow(g: Gfx, shadow: PathData, box: PathData, sh: app.palladium.engine.css.Shadow) {
        g.save()
        val frame = PathData().rect(-1e5, -1e5, 2e5, 2e5); frame.ops.addAll(box.ops); frame.evenOdd = true
        g.clipPath(frame)
        g.drawShadow(shadow, sh.color, sh.blur)
        g.restore()
    }
    private fun isAncestorOrSelf(a: Box, b: Box): Boolean { var x: Box? = b; while (x != null) { if (x === a) return true; x = x.parent }; return false }

    private fun stickyOffset(b: Box): Double {
        if (b.style.position != "sticky") return 0.0
        val top = b.style.top
        if (top.isAuto) return 0.0
        val (_, docY) = tree.layout.docPos(b)
        val t = top.resolve(opts.viewportH)
        val viewTop = opts.scrollY + t
        if (docY >= viewTop) return 0.0
        val p = b.parent ?: return 0.0
        val (_, pY) = tree.layout.docPos(p)
        val limit = pY + p.h - p.bb - p.pb - (docY + b.h)
        return min(viewTop - docY, max(0.0, limit))
    }

    private fun paintStackingContext(g: Gfx, b: Box, isRoot: Boolean = false) {
        val s = b.style
        if (s.visibility == "collapse") return
        g.save()
        val fixedDx = if (b.isFixedPos) opts.scrollX else 0.0; val fixedDy = if (b.isFixedPos) opts.scrollY else 0.0
        if (b.isFixedPos) g.translate(opts.scrollX, opts.scrollY)
        val sdy = stickyOffset(b)
        g.translate(b.x + b.relX, b.y + b.relY + sdy)
        val dX = fixedDx + b.x + b.relX; val dY = fixedDy + b.y + b.relY + sdy
        offX += dX; offY += dY
        var layer = false
        val transformed = b.style.transform.isNotEmpty() || b.style.translate.isNotEmpty()
        if (transformed) noCull++
        applyTransform(g, b)
        if (s.clipPath != "none") clipPathFor(b)?.let { g.clipPath(it) }
        if (s.clip != "auto") legacyClip(b)?.let { g.clipRect(it[0], it[1], it[2], it[3]) }
        val cm = if (hitOnly) null else filterMatrix(s.filter)
        val blur = if (hitOnly) 0.0 else filterBlur(s.filter)
        val alpha = if (hitOnly) 1.0 else s.opacity * filterOpacity(s.filter)   // opacity, filters and masks change pixels, not what a point hits
        // a mask clears everything outside the border box anyway (mask-clip): clipping first keeps the layer that small (a GPU canvas sizes it by the clip)
        if (s.masks.isNotEmpty()) g.clipRect(0.0, 0.0, b.w, b.h)
        if (!hitOnly && (alpha < 1.0 || cm != null || blur > 0 || s.masks.isNotEmpty())) { g.saveLayer(alpha, cm, blur); layer = true }
        val ls = layersOf(b); val neg = ls.neg; val zero = ls.zero; val pos = ls.pos
        if (!isRoot || true) paintDecorations(g, b, isRoot)
        for (l in neg) paintLayer(g, l)
        paintContents(g, b)
        for (l in zero) paintLayer(g, l)
        for (l in pos) paintLayer(g, l)
        if (!hitOnly) { paintOutline(g, b); if (s.masks.isNotEmpty()) applyMasks(g, b) }
        if (layer) g.restore()
        g.restore()
        if (transformed) noCull--
        offX -= dX; offY -= dY
    }

    private fun applyMasks(g: Gfx, b: Box) {
        val s = b.style
        g.setMaskMode(true)
        // mask layers are composited together; approximate with the first image layer
        val layer = s.masks.first()
        val img = layer.image
        val (ox, oy, ow, oh) = when (layer.origin) { "content-box" -> R4(b.bl + b.pl, b.bt + b.pt, b.contentW, b.contentH); "padding-box" -> R4(b.bl, b.bt, b.w - b.bl - b.br, b.h - b.bt - b.bb); else -> R4(0.0, 0.0, b.w, b.h) }
        when (img) {
            is BgImage.Url -> {
                val url = UrlUtil.resolve(tree.doc.url, img.url)
                val svg = host.svgImage(url)
                val raster = if (svg == null) host.image(url) else null
                val svgViewport = svg?.let(::svgFixedSize)
                val isz: Pair<Double, Double>? = when { svg != null -> svgViewport ?: svgSize(svg); raster != null -> g.imageSize(raster); else -> null }
                if (isz == null) { (tree.layout.res as? Resources)?.image(url); g.fillRect(-1e5, -1e5, 2e5, 2e5, 0); g.setMaskMode(false); return }
                val (tw, th) = tileSize(layer, ow, oh, isz)
                val tx = ox + layer.posX.resolve(ow - tw); val ty = oy + layer.posY.resolve(oh - th)
                if (layer.repeatX == "no-repeat" && layer.repeatY == "no-repeat") {
                    // clear everything outside the mask tile
                    val outside = PathData().rect(-1e5, -1e5, 2e5, 2e5); outside.ops.addAll(PathData().rect(tx, ty, tw, th).ops); outside.evenOdd = true
                    g.fillPath(outside, Paint.Solid(0))
                }
                tile(0.0, 0.0, b.w, b.h, tx, ty, tw, th, layer) { x, y ->
                    if (svg != null) SvgPainter(measurer, host, tree.doc.url, tree.styles).paint(g, svg, x, y, tw, th, imageViewport = svgViewport)
                    else g.drawImage(raster!!, 0.0, 0.0, isz.first, isz.second, x, y, tw, th)
                }
            }
            is BgImage.Grad -> { gradientPaint(img.g, ox, oy, ow, oh)?.let { g.fillPath(PathData().rect(-1e5, -1e5, 2e5, 2e5), it) } }
            null -> {}
        }
        g.setMaskMode(false)
    }

    private fun svgSize(svg: Element): Pair<Double, Double> {
        val vb = svg.getAttribute("viewbox")?.trim()?.let { Scan.splitWsComma(it) }?.mapNotNull { it.toDoubleFast() }
        val w = svg.getAttribute("width")?.let { Scan.leadingNumber(it)?.toDoubleFast() } ?: vb?.getOrNull(2) ?: 24.0
        val h = svg.getAttribute("height")?.let { Scan.leadingNumber(it)?.toDoubleFast() } ?: vb?.getOrNull(3) ?: 24.0
        return w to h
    }

    private fun paintLayer(g: Gfx, l: Layer) {
        g.save()
        for (c in l.clips) g.clipRect(c[0], c[1], c[2], c[3])
        g.translate(l.ox, l.oy)
        shifted(l.ox, l.oy) {
            if (createsSC(l.box)) paintStackingContext(g, l.box)
            else {
                // positioned, z-index auto: paint like a stacking context but its positioned descendants live in the parent context
                g.save()
                val fx = if (l.box.isFixedPos) opts.scrollX else 0.0; val fy = if (l.box.isFixedPos) opts.scrollY else 0.0
                if (l.box.isFixedPos) g.translate(opts.scrollX, opts.scrollY)
                g.translate(l.box.x + l.box.relX, l.box.y + l.box.relY)
                shifted(fx + l.box.x + l.box.relX, fy + l.box.y + l.box.relY) {
                    if (l.box.style.clip != "auto") legacyClip(l.box)?.let { g.clipRect(it[0], it[1], it[2], it[3]) }
                    paintDecorations(g, l.box, false)
                    paintContents(g, l.box)
                    if (!hitOnly) paintOutline(g, l.box)
                }
                g.restore()
            }
        }
        g.restore()
    }

    /** Paint b's children (normal flow) with g's origin at b's border-box origin. */
    private fun paintContents(g: Gfx, b: Box) {
        if (b is ReplacedBox) {
            if (!hitOnly) paintReplaced(g, b)
            else if (b.style.visibility == "visible") when (b.kind) {
                ReplacedKind.IFRAME -> paintFrameBox(g, b)
                ReplacedKind.VIDEO, ReplacedKind.AUDIO -> hitMediaControls(g, b)
                else -> Unit
            }
            return // its box took the hit in paintDecorations
        }
        if (b !is BlockBox) return
        val s = b.style
        var scrolledBy: Element? = null
        g.save()
        if (s.clipsOverflow) {
            val rr = innerRadii(b)
            if (rr != null) g.clipPath(PathData().rrect(b.bl, b.bt, b.w - b.bl - b.br, b.h - b.bt - b.bb, rr))
            else if (s.overflowX != "visible" && s.overflowY != "visible") g.clipRect(b.bl, b.bt, b.w - b.bl - b.br, b.h - b.bt - b.bb)
            else if (s.overflowX != "visible") g.clipRect(b.bl, -1e6, b.w - b.bl - b.br, 2e6)
            else g.clipRect(-1e6, b.bt, 2e6, b.h - b.bt - b.bb)
            val el = b.element
            if (el != null) { g.translate(-el.scrollLeft, -el.scrollTop); offX -= el.scrollLeft; offY -= el.scrollTop; scrolledBy = el }
        }
        g.translate(b.childOffsetX, b.childOffsetY)
        offX += b.childOffsetX; offY += b.childOffsetY
        if (!hitOnly) b.marker?.let { paintMarker(g, b, it) }
        if (b.inlineContent || b.lines.isNotEmpty()) paintLines(g, b)
        // blocks in order, then floats (CSS 2.1 Appendix E: block backgrounds, then floats: a later paragraph's box must not cover an earlier float, nor
        // for taps), and the rows of a table before their cells (a row spanned by an earlier row's cell must not cover that cell)
        var later: ArrayList<() -> Unit>? = null
        fun later(f: () -> Unit) { (later ?: ArrayList<() -> Unit>().also { later = it }).add(f) }
        val layeredRows = (b.kind == Kind.TABLE_ROW_GROUP || b.kind == Kind.TABLE) && b.children.count { it is BlockBox && it.kind == Kind.TABLE_ROW && !isLayer(it) } > 1
        for (c in b.children) {
            if (isLayer(c)) continue
            when {
                c is InlineBox || c is TextBox || c is BreakBox -> {}
                c.isFloat -> if (b !== floatsAfter) later { paintAtomic(g, c) }
                c is BlockBox && c.inlineLevel -> {} // painted via lines
                c is ReplacedBox && c.inlineLevel && !c.isFloat -> {}
                layeredRows && c is BlockBox && c.kind == Kind.TABLE_ROW -> paintBlock(g, c, DECORATIONS)
                // floats in a block's inline content (the anonymous block that holds a thumbnail, a paragraph with a floated image) also come after the blocks that follow
                c is BlockBox && c.inlineContent && !c.style.clipsOverflow && floatsOf(c).isNotEmpty() -> { val saved = floatsAfter; floatsAfter = c; paintBlock(g, c); floatsAfter = saved; later { paintFloatsOf(g, c) } }
                else -> paintBlock(g, c)
            }
        }
        if (layeredRows) for (c in b.children) if (!isLayer(c) && c is BlockBox && c.kind == Kind.TABLE_ROW && !c.isFloat) paintBlock(g, c, CONTENTS)
        later?.forEach { it() }
        // floats nested in inline content
        if (b.inlineContent && b !== floatsAfter) for (c in floatsInInline(b)) if (!isLayer(c)) paintAtomic(g, c)
        g.restore()
        offX -= b.childOffsetX; offY -= b.childOffsetY
        scrolledBy?.let { offX += it.scrollLeft; offY += it.scrollTop }
        if (!hitOnly) paintScrollbars(g, b)
    }

    /** The block whose inline-level floats [paintContents] leaves out because its parent paints them after the following blocks. */
    private var floatsAfter: Box? = null
    /** Those floats, with g at the parent's content origin. */
    private fun paintFloatsOf(g: Gfx, c: BlockBox) {
        val top = offY + c.y + c.relY
        if (!visibleY(top - 200, top + max(c.h, c.scrollH) + 200)) return
        g.save()
        g.translate(c.x + c.relX, c.y + c.relY)
        shifted(c.x + c.relX, c.y + c.relY) {
            g.translate(c.childOffsetX, c.childOffsetY); offX += c.childOffsetX; offY += c.childOffsetY
            for (f in floatsOf(c)) paintAtomic(g, f)
            offX -= c.childOffsetX; offY -= c.childOffsetY
        }
        g.restore()
    }
    /** The floats [paintContents] paints for [c]: its own float children, then the ones inside its inline boxes. */
    private fun floatsOf(c: BlockBox): List<Box> = c.children.filter { it.isFloat && !isLayer(it) } + floatsInInline(c).filter { !isLayer(it) }

    private fun floatsInInline(b: Box): List<Box> {
        val out = ArrayList<Box>()
        fun walk(x: Box) { for (c in x.children) { if (c.isFloat) out.add(c) else if (c is InlineBox) walk(c) } }
        for (c in b.children) if (c is InlineBox) walk(c)
        return out
    }

    /** [part]: [DECORATIONS] and [CONTENTS] paint a table row in two steps (see [paintContents]); [ALL] is everything at once. */
    private fun paintBlock(g: Gfx, c: Box, part: Int = ALL) {
        val top = offY + c.y + c.relY
        val extent = max(c.h, (c as? BlockBox)?.scrollH ?: 0.0)
        if (!visibleY(top - 200, top + extent + 200) && !(c is BlockBox && hasOverflowingDescendants(c))) return
        g.save()
        g.translate(c.x + c.relX, c.y + c.relY)
        shifted(c.x + c.relX, c.y + c.relY) {
            if (part != CONTENTS) paintDecorations(g, c, false)
            if (part != DECORATIONS) { paintContents(g, c); if (!hitOnly) paintOutline(g, c) }
        }
        g.restore()
    }

    /** Conservative check for content escaping the box vertically (floats/negative margins are rare; check direct children only). */
    private fun hasOverflowingDescendants(b: BlockBox): Boolean = b.children.any { it.isFloat && (it.y + it.h > b.h || it.y < 0) || it.y < -50 }

    /** Floats and inline-blocks: painted atomically (as if a stacking context, positioned descendants excepted). */
    private fun paintAtomic(g: Gfx, c: Box) {
        val top = offY + c.y + c.relY
        if (!visibleY(top - 100, top + max(c.h, (c as? BlockBox)?.scrollH ?: 0.0) + 100)) return
        g.save()
        g.translate(c.x + c.relX, c.y + c.relY)
        shifted(c.x + c.relX, c.y + c.relY) {
            paintDecorations(g, c, false)
            paintContents(g, c)
            if (!hitOnly) paintOutline(g, c)
        }
        g.restore()
    }

    // ------------------------------------------------------------------ inline content
    private fun paintLines(g: Gfx, b: BlockBox) {
        val clipTop = opts.scrollY - 2000; val clipBottom = opts.scrollY + opts.viewportH + 2000
        for (line in b.lines) {
            if (!lineReaches(offY + line.y - 50, offY + line.y + line.height + 50)) continue
            for (f in line.fragments) {
                when (f) {
                    is InlineEdgeFragment -> paintInlineEdge(g, f)
                    is TextFragment -> paintText(g, f)
                    is AtomicFragment -> if (!isLayer(f.box)) paintAtomic(g, f.box)
                }
            }
        }
        // hit areas for inline boxes
    }

    private fun paintInlineEdge(g: Gfx, f: InlineEdgeFragment) {
        val b = f.box; val s = b.style
        val x = f.x + (if (f.first) b.ml else 0.0)
        val w = f.w - (if (f.first) b.ml else 0.0) - (if (f.last) b.mr else 0.0)
        if (s.visibility == "visible") g.hitArea(x, f.y, w, f.h, b.element)   // hidden boxes take no taps (Wikipedia's invisible full-screen menu mask)
        if (s.visibility != "visible" || hitOnly) return
        val radii = radiiFor(s, w, f.h)
        for (sh in s.boxShadow) if (!sh.inset) outerShadow(g, PathData().rrect(x + sh.x - sh.spread, f.y + sh.y - sh.spread, w + sh.spread * 2, f.h + sh.spread * 2, radii), PathData().rrect(x, f.y, w, f.h, radii), sh)
        if (s.backgroundColor != Color.TRANSPARENT) g.fillPath(PathData().rrect(x, f.y, w, f.h, radii), Paint.Solid(s.backgroundColor))
        if (s.backgrounds.isNotEmpty()) paintBgImages(g, s, x, f.y, w, f.h, x, f.y, w, f.h, PathData().rrect(x, f.y, w, f.h, radii), b)
        val bw = doubleArrayOf(b.bt, if (f.last) b.br else 0.0, b.bb, if (f.first) b.bl else 0.0)
        paintBorders(g, s, x, f.y, w, f.h, bw, radii)
    }

    private fun decorationsFor(tb: TextBox): List<Pair<String, Int>> = decoCache.getOrPut(tb) {
        val out = ArrayList<Pair<String, Int>>()
        var p: Box? = tb.parent
        // own style decorations are inherited from the parent element via anonymous style; walk element ancestors
        while (p != null) {
            val ps = p.style
            for (l in ps.textDecorationLine) { val c = if (ps.textDecorationColor == Color.CURRENT) ps.color else ps.textDecorationColor; out.add(l to c) }
            if (p is BlockBox && (p.inlineLevel || p.isFloat || p.isOutOfFlow)) break
            if (p.isOutOfFlow) break
            p = p.parent
        }
        out
    }

    private fun paintText(g: Gfx, f: TextFragment) {
        val s = f.style
        if (s.visibility == "visible") g.hitArea(f.x, f.y, f.w, f.ascent + s.fontSize * 0.25, f.node?.parent.let { if (it is app.palladium.engine.dom.ShadowRoot) it.host else it } ?: f.box.node)
        if (s.visibility != "visible" || hitOnly) return
        val font = fontOf(s)
        val baseline = f.y + f.ascent
        val color = s.webkitTextFillColor ?: s.color
        // highlights (find/selection)
        for (h in opts.highlights) if (h.node === f.node) paintHighlight(g, f, h)
        for (sh in s.textShadow) {
            if (sh.blur > 0) { g.saveLayer(1.0, null, sh.blur / 2); g.drawText(f.text, f.x + sh.x, baseline + sh.y, font, sh.color, s.letterSpacing); g.restore() }
            else g.drawText(f.text, f.x + sh.x, baseline + sh.y, font, sh.color, s.letterSpacing)
        }
        if (Color.alpha(color) > 0) g.drawText(f.text, f.x, baseline, font, color, s.letterSpacing)
        val decos = decorationsFor(f.box)
        if (decos.isNotEmpty()) {
            val th = max(1.0, s.fontSize / 14.0)
            for ((kind, c) in decos) {
                val y = when (kind) { "underline" -> baseline + max(1.0, s.fontSize * 0.1); "overline" -> f.y; else -> baseline - measurer.xHeight(font) * 0.55 }
                g.fillRect(f.x, y, f.w, th, c)
            }
        }
    }

    private fun paintHighlight(g: Gfx, f: TextFragment, h: Highlight) {
        // compute char range overlap between fragment text and node data: approximate via substring search
        val data = (f.node as? Text)?.data ?: return
        val frag = f.text
        val idx = data.indexOf(frag.trim()).takeIf { it >= 0 } ?: return
        val fStart = idx; val fEnd = idx + frag.trim().length
        val a = max(h.start, fStart); val e = min(h.end, fEnd)
        if (a >= e) return
        val font = fontOf(f.style)
        val lead = frag.length - frag.trimStart().length
        val x0 = f.x + measurer.width(frag.substring(0, lead + (a - fStart)), font)
        val x1 = f.x + measurer.width(frag.substring(0, min(frag.length, lead + (e - fStart))), font)
        g.fillRect(x0, f.y, x1 - x0, f.ascent + f.style.fontSize * 0.25, h.color)
    }

    private fun paintMarker(g: Gfx, b: BlockBox, m: MarkerBox) {
        if (m.inside && b.lines.isEmpty()) return
        val s = m.style
        if (s.visibility != "visible") return
        val font = fontOf(s)
        val firstLine = b.lines.firstOrNull()
        val baseline = (firstLine?.let { it.y + it.baseline }) ?: measurer.ascent(font)
        val x = if (m.inside) (firstLine?.x ?: 0.0) - m.markerW else -m.markerW - (if (m.bullet != null) s.fontSize * 0.5 else 0.0)
        if (m.imageUrl != null) {
            val img = host.image(m.imageUrl) ?: return
            val sz = g.imageSize(img) ?: return
            g.drawImage(img, 0.0, 0.0, sz.first, sz.second, x, baseline - sz.second, sz.first, sz.second)
            return
        }
        val text = m.text ?: return
        if (m.bullet != null) {
            // draw geometric bullets for consistent rendering
            val r = s.fontSize * 0.18
            val cx = -s.fontSize * 0.5 - r - (if (m.inside) -m.markerW else 0.0) + (if (m.inside) (firstLine?.x ?: 0.0) else 0.0)
            val cy = baseline - measurer.xHeight(font) * 0.5 - 0.0
            when (s.listStyleType) {
                "circle" -> g.strokePath(PathData().ellipse(cx, cy, r, r), Paint.Solid(s.color), Stroke(1.0))
                "square" -> g.fillRect(cx - r, cy - r, r * 2, r * 2, s.color)
                "disclosure-open", "disclosure-closed" -> g.drawText(text, x, baseline, font, s.color)
                else -> g.fillPath(PathData().ellipse(cx, cy, r, r), Paint.Solid(s.color))
            }
        } else g.drawText(text, x, baseline, font, s.color)
    }

    // ------------------------------------------------------------------ decorations
    fun radiiFor(s: ComputedStyle, w: Double, h: Double): DoubleArray {
        val r = DoubleArray(8)
        for (i in 0..3) { r[i * 2] = max(0.0, s.radii[i].first.resolve(w)); r[i * 2 + 1] = max(0.0, s.radii[i].second.resolve(h)) }
        // scale down overlapping radii
        var f = 1.0
        fun chk(sum: Double, len: Double) { if (sum > len && sum > 0) f = min(f, len / sum) }
        chk(r[0] + r[2], w); chk(r[4] + r[6], w); chk(r[1] + r[7], h); chk(r[3] + r[5], h)
        if (f < 1) for (i in 0..7) r[i] *= f
        return r
    }
    private fun hasRadius(r: DoubleArray) = r.any { it > 0 }
    private fun innerRadii(b: Box): DoubleArray? {
        val r = radiiFor(b.style, b.w, b.h)
        if (!hasRadius(r)) return null
        val ins = doubleArrayOf(b.bl, b.bt, b.br, b.bt, b.br, b.bb, b.bl, b.bb)
        return DoubleArray(8) { max(0.0, r[it] - ins[it]) }
    }

    private fun paintDecorations(g: Gfx, b: Box, isRoot: Boolean) {
        val s = b.style
        if (s.visibility == "visible") g.hitArea(0.0, 0.0, b.w, b.h, b.element ?: (b.parent?.element))
        if (b is InlineBox || b is TextBox || hitOnly) return
        if (s.visibility != "visible") return
        val w = b.w; val h = b.h
        if (b is BlockBox && b.kind == Kind.TABLE_CELL && b.style.emptyCells == "hide" && b.children.isEmpty()) return
        val radii = radiiFor(s, w, h)
        val shape = PathData().rrect(0.0, 0.0, w, h, radii)
        for (sh in s.boxShadow.reversed()) if (!sh.inset) {
            val rr = DoubleArray(8) { if (radii[it] > 0) radii[it] + sh.spread else radii[it] }
            outerShadow(g, PathData().rrect(sh.x - sh.spread, sh.y - sh.spread, w + sh.spread * 2, h + sh.spread * 2, rr), shape, sh)
        }
        val skipBg = isRoot || (rootBgFromBody && b.element?.isHtml("body") == true)
        if (!skipBg) {
            val clipBox = s.backgrounds.lastOrNull()?.clip ?: s.raw["background-clip"]?.substringAfterLast(',')?.trim() ?: "border-box"
            if (s.backgroundColor != Color.TRANSPARENT) {
                val (cx, cy, cw, ch) = boxRect(b, clipBox)
                if (hasRadius(radii)) g.fillPath(if (clipBox == "border-box") shape else PathData().rrect(cx, cy, cw, ch, innerRadii(b) ?: radii), Paint.Solid(s.backgroundColor))
                else g.fillRect(cx, cy, cw, ch, s.backgroundColor)
            }
            if (s.backgrounds.isNotEmpty()) {
                val (px, py, pw, ph) = boxRect(b, "padding-box")
                paintBgImages(g, s, 0.0, 0.0, w, h, px, py, pw, ph, if (hasRadius(radii)) shape else null, b)
            }
        }
        for (sh in s.boxShadow) if (sh.inset) {
            g.save()
            val ir = innerRadii(b) ?: DoubleArray(8)
            g.clipPath(PathData().rrect(b.bl, b.bt, w - b.bl - b.br, h - b.bt - b.bb, ir))
            val hole = PathData().rrect(b.bl + sh.x + sh.spread, b.bt + sh.y + sh.spread, w - b.bl - b.br - sh.spread * 2, h - b.bt - b.bb - sh.spread * 2, ir)
            val frame = PathData().rect(-w, -h, w * 3, h * 3); frame.ops.addAll(hole.ops); frame.evenOdd = true
            g.drawShadow(frame, sh.color, sh.blur)
            g.restore()
        }
        val bw = if (b is BlockBox && b.kind == Kind.TABLE_CELL && b.collapseOverride) doubleArrayOf(b.bt, b.br, b.bb, b.bl) else doubleArrayOf(b.bt, b.br, b.bb, b.bl)
        paintBorders(g, s, 0.0, 0.0, w, h, bw, radii)
    }

    private data class R4(val x: Double, val y: Double, val w: Double, val h: Double)
    private fun boxRect(b: Box, which: String): R4 = when (which) {
        "padding-box" -> R4(b.bl, b.bt, b.w - b.bl - b.br, b.h - b.bt - b.bb)
        "content-box" -> R4(b.bl + b.pl, b.bt + b.pt, b.contentW, b.contentH)
        else -> R4(0.0, 0.0, b.w, b.h)
    }

    private fun paintOutline(g: Gfx, b: Box) {
        val s = b.style
        if (s.outlineWidth <= 0 || s.outlineStyle == "none" || s.visibility != "visible") return
        val o = s.outlineOffset + s.outlineWidth
        val ow = s.outlineWidth
        val style = if (s.outlineStyle == "auto") "solid" else s.outlineStyle
        val r = radiiFor(s, b.w, b.h).map { if (it > 0) it + o else 0.0 }.toDoubleArray()
        val p = PathData().rrect(-o + ow / 2, -o + ow / 2, b.w + 2 * o - ow, b.h + 2 * o - ow, r)
        g.strokePath(p, Paint.Solid(s.outlineColor), Stroke(ow, dashes = dashFor(style, ow)))
    }

    private fun dashFor(style: String, w: Double): DoubleArray? = when (style) { "dashed" -> doubleArrayOf(w * 3, w * 2); "dotted" -> doubleArrayOf(w, w); else -> null }

    fun paintBorders(g: Gfx, s: ComputedStyle, x: Double, y: Double, w: Double, h: Double, bw: DoubleArray, radii: DoubleArray) {
        val (t, r, bo, l) = listOf(bw[0], bw[1], bw[2], bw[3])
        if (t <= 0 && r <= 0 && bo <= 0 && l <= 0) return
        val styles = arrayOf(s.borderTopStyle, s.borderRightStyle, s.borderBottomStyle, s.borderLeftStyle)
        val colors = intArrayOf(s.borderTopColor, s.borderRightColor, s.borderBottomColor, s.borderLeftColor)
        val uniform = styles.all { it == styles[0] } && colors.all { it == colors[0] }
        if (uniform && (styles[0] == "solid" || hasRadius(radii) && styles[0] !in setOf("dashed", "dotted", "double"))) {
            val outer = PathData().rrect(x, y, w, h, radii)
            val ir = DoubleArray(8) { i -> max(0.0, radii[i] - (if (i % 2 == 0) (if (i == 0 || i == 6) l else r) else (if (i == 1 || i == 3) t else bo))) }
            val inner = PathData().rrect(x + l, y + t, w - l - r, h - t - bo, ir)
            outer.ops.addAll(inner.ops); outer.evenOdd = true
            g.fillPath(outer, Paint.Solid(colors[0]))
            return
        }
        // per-side trapezoids
        fun side(i: Int, pts: DoubleArray) {
            val st = styles[i]; var c = colors[i]
            val width = bw[i]
            if (width <= 0 || st == "none" || st == "hidden" || Color.alpha(c) == 0) return
            when (st) {
                "dashed", "dotted" -> {
                    // stroke along the centre line of the side
                    val (x1, y1, x2, y2) = when (i) { 0 -> listOf(x, y + t / 2, x + w, y + t / 2); 1 -> listOf(x + w - r / 2, y, x + w - r / 2, y + h); 2 -> listOf(x, y + h - bo / 2, x + w, y + h - bo / 2); else -> listOf(x + l / 2, y, x + l / 2, y + h) }
                    g.strokePath(PathData().moveTo(x1, y1).lineTo(x2, y2), Paint.Solid(c), Stroke(width, if (st == "dotted") "round" else "butt", dashes = if (st == "dotted") doubleArrayOf(0.0, width * 2) else doubleArrayOf(width * 2, width * 1.5)))
                    return
                }
                "inset", "groove" -> if (i == 0 || i == 3) c = shade(c, 0.6)
                "outset", "ridge" -> if (i == 1 || i == 2) c = shade(c, 0.6)
            }
            val p = PathData().moveTo(pts[0], pts[1]).lineTo(pts[2], pts[3]).lineTo(pts[4], pts[5]).lineTo(pts[6], pts[7]).close()
            if (st == "double" && width >= 3) {
                g.save(); g.clipPath(p)
                val third = width / 3
                val ox = x; val oy = y
                val outer = PathData().rect(ox, oy, w, h); val mid1 = PathData().rect(ox + l / 3, oy + t / 3, w - (l + r) / 3, h - (t + bo) / 3)
                outer.ops.addAll(mid1.ops); outer.evenOdd = true; g.fillPath(outer, Paint.Solid(c))
                val in1 = PathData().rect(ox + l * 2 / 3, oy + t * 2 / 3, w - (l + r) * 2 / 3, h - (t + bo) * 2 / 3); val in2 = PathData().rect(ox + l, oy + t, w - l - r, h - t - bo)
                in1.ops.addAll(in2.ops); in1.evenOdd = true; g.fillPath(in1, Paint.Solid(c))
                g.restore()
                return
            }
            g.fillPath(p, Paint.Solid(c))
        }
        side(0, doubleArrayOf(x, y, x + w, y, x + w - r, y + t, x + l, y + t))
        side(1, doubleArrayOf(x + w, y, x + w, y + h, x + w - r, y + h - bo, x + w - r, y + t))
        side(2, doubleArrayOf(x + w, y + h, x, y + h, x + l, y + h - bo, x + w - r, y + h - bo))
        side(3, doubleArrayOf(x, y + h, x, y, x + l, y + t, x + l, y + h - bo))
    }
    private fun shade(c: Int, k: Double) = Color.argb(Color.alpha(c), (Color.red(c) * k).toInt(), (Color.green(c) * k).toInt(), (Color.blue(c) * k).toInt())

    // ------------------------------------------------------------------ backgrounds
    private fun paintBgImages(g: Gfx, s: ComputedStyle, bx: Double, by: Double, bw: Double, bh: Double, px: Double, py: Double, pw: Double, ph: Double, clipShape: PathData?, owner: Box) {
        for (layer in s.backgrounds.reversed()) {
            val img = layer.image ?: continue
            g.save()
            // clip
            val (cx, cy, cw, ch) = when (layer.clip) { "padding-box" -> R4(px, py, pw, ph); "content-box" -> R4(px + owner.pl, py + owner.pt, pw - owner.pl - owner.pr, ph - owner.pt - owner.pb); else -> R4(bx, by, bw, bh) }
            if (clipShape != null && layer.clip == "border-box") g.clipPath(clipShape) else g.clipRect(cx, cy, cw, ch)
            // positioning area
            var (ox, oy, ow, oh) = when (layer.origin) { "border-box" -> R4(bx, by, bw, bh); "content-box" -> R4(px + owner.pl, py + owner.pt, pw - owner.pl - owner.pr, ph - owner.pt - owner.pb); else -> R4(px, py, pw, ph) }
            if (layer.attachment == "fixed") { ox = opts.scrollX - 0.0; oy = opts.scrollY; ow = opts.viewportW; oh = opts.viewportH }
            when (img) {
                is BgImage.Grad -> {
                    val (tw, th) = tileSize(layer, ow, oh, null)
                    val tx = ox + layer.posX.resolve(ow - tw); val ty = oy + layer.posY.resolve(oh - th)
                    val paint = gradientPaint(img.g, tx, ty, tw, th)
                    if (paint != null) {
                        if (layer.repeatX == "no-repeat" && layer.repeatY == "no-repeat" || (tw >= ow && th >= oh)) g.fillPath(PathData().rect(tx, ty, tw, th).let { if (tw >= ow && th >= oh) PathData().rect(cx, cy, cw, ch) else it }, paint)
                        else tile(cx, cy, cw, ch, tx, ty, tw, th, layer) { x, y -> g.fillPath(PathData().rect(x, y, tw, th), gradientPaint(img.g, x, y, tw, th)!!) }
                    }
                }
                is BgImage.Url -> {
                    val url = UrlUtil.resolve(tree.doc.url, img.url)
                    val svg = host.svgImage(url)
                    val handle = if (svg == null) host.image(url) else null
                    val svgViewport = svg?.let(::svgFixedSize)
                    val isz = if (svg != null) svgViewport ?: svgSize(svg) else handle?.let { g.imageSize(it) }
                    if (isz == null || (svg == null && handle == null)) { g.restore(); continue }
                    val (tw, th) = tileSize(layer, ow, oh, isz)
                    if (tw <= 0 || th <= 0) { g.restore(); continue }
                    val tx = ox + layer.posX.resolve(ow - tw); val ty = oy + layer.posY.resolve(oh - th)
                    tile(cx, cy, cw, ch, tx, ty, tw, th, layer) { x, y ->
                        if (svg != null) SvgPainter(measurer, host, tree.doc.url, tree.styles).paint(g, svg, x, y, tw, th, imageViewport = svgViewport)
                        else g.drawImage(handle!!, 0.0, 0.0, isz.first, isz.second, x, y, tw, th)
                    }
                }
            }
            g.restore()
        }
    }

    private inline fun tile(cx: Double, cy: Double, cw: Double, ch: Double, tx: Double, ty: Double, tw: Double, th: Double, layer: BgLayer, draw: (Double, Double) -> Unit) {
        val rx = layer.repeatX != "no-repeat"; val ry = layer.repeatY != "no-repeat"
        var x0 = tx; var y0 = ty
        if (rx) { while (x0 > cx) x0 -= tw; }
        if (ry) { while (y0 > cy) y0 -= th }
        val x1 = if (rx) cx + cw else x0 + 0.1; val y1 = if (ry) cy + ch else y0 + 0.1
        var count = 0
        var y = y0
        while (y < y1 && count < 4000) {
            var x = x0
            while (x < x1 && count < 4000) { draw(x, y); x += tw; count++; if (!rx) break }
            y += th; if (!ry) break
        }
    }

    private fun tileSize(layer: BgLayer, ow: Double, oh: Double, intrinsic: Pair<Double, Double>?): Pair<Double, Double> {
        val iw = intrinsic?.first; val ih = intrinsic?.second
        return when (layer.sizeMode) {
            "cover" -> if (iw != null && ih != null && iw > 0 && ih > 0) { val k = max(ow / iw, oh / ih); iw * k to ih * k } else ow to oh
            "contain" -> if (iw != null && ih != null && iw > 0 && ih > 0) { val k = min(ow / iw, oh / ih); iw * k to ih * k } else ow to oh
            else -> {
                val w = layer.sizeW; val h = layer.sizeH
                when {
                    w.isAuto && h.isAuto -> (iw ?: ow) to (ih ?: oh)
                    w.isAuto -> { val hh = h.resolve(oh); (if (iw != null && ih != null && ih > 0) hh * iw / ih else ow) to hh }
                    h.isAuto -> { val ww = w.resolve(ow); ww to (if (iw != null && ih != null && iw > 0) ww * ih / iw else oh) }
                    else -> w.resolve(ow) to h.resolve(oh)
                }
            }
        }
    }

    fun gradientPaint(gr: Gradient, x: Double, y: Double, w: Double, h: Double): Paint? {
        if (gr.stops.isEmpty()) return null
        when (gr.kind) {
            "linear-gradient" -> {
                var angle = gr.angleDeg
                gr.toCorner?.let { c ->
                    val parts = Scan.words(c).toSet()
                    angle = when {
                        parts == setOf("top") -> 0.0; parts == setOf("right") -> 90.0; parts == setOf("bottom") -> 180.0; parts == setOf("left") -> 270.0
                        else -> {
                            val vx = if ("right" in parts) 1.0 else -1.0; val vy = if ("bottom" in parts) 1.0 else -1.0
                            // perpendicular to the diagonal between the other two corners
                            Math.toDegrees(atan2(vx * h, -vy * w)).let { a -> (a + 360) % 360 }
                        }
                    }
                }
                val rad = Math.toRadians(angle)
                val dx = sin(rad); val dy = -cos(rad)
                val len = abs(w * sin(rad)) + abs(h * cos(rad))
                val cx = x + w / 2; val cy = y + h / 2
                val (offs, cols) = resolveStops(gr.stops, len)
                return Paint.Linear(cx - dx * len / 2, cy - dy * len / 2, cx + dx * len / 2, cy + dy * len / 2, offs, cols, gr.repeating)
            }
            "radial-gradient" -> {
                val cx = x + gr.cx.resolve(w); val cy = y + gr.cy.resolve(h)
                val dl = cx - x; val dr = x + w - cx; val dt = cy - y; val db = y + h - cy
                var rx: Double; var ry: Double
                if (gr.rx != null) { rx = gr.rx.resolve(w); ry = (gr.ry ?: gr.rx).resolve(h) }
                else {
                    val circle = gr.shape == "circle"
                    when (gr.sizeKw) {
                        "closest-side" -> { rx = min(dl, dr); ry = min(dt, db); if (circle) { rx = min(rx, ry); ry = rx } }
                        "farthest-side" -> { rx = max(dl, dr); ry = max(dt, db); if (circle) { rx = max(rx, ry); ry = rx } }
                        "closest-corner" -> { val ax = min(dl, dr); val ay = min(dt, db); if (circle) { rx = hypot(ax, ay); ry = rx } else { rx = ax * sqrt(2.0); ry = ay * sqrt(2.0) } }
                        else -> { val ax = max(dl, dr); val ay = max(dt, db); if (circle) { rx = hypot(ax, ay); ry = rx } else { rx = ax * sqrt(2.0); ry = ay * sqrt(2.0) } }
                    }
                }
                val (offs, cols) = resolveStops(gr.stops, max(rx, 0.001))
                return Paint.Radial(cx, cy, max(rx, 0.001), max(ry, 0.001), offs, cols, gr.repeating)
            }
            "conic-gradient" -> {
                val (offs, cols) = resolveStops(gr.stops, 100.0, conic = true)
                return Paint.Conic(x + gr.cx.resolve(w), y + gr.cy.resolve(h), gr.angleDeg, offs, cols, gr.repeating)
            }
        }
        return null
    }

    private fun resolveStops(stops: List<GradientStop>, len: Double, conic: Boolean = false): Pair<DoubleArray, IntArray> {
        val n = stops.size
        val pos = arrayOfNulls<Double>(n)
        for (i in 0 until n) pos[i] = stops[i].pos?.let { if (conic) it.resolve(100.0) / 100.0 else it.resolve(len) / len }
        if (pos[0] == null) pos[0] = 0.0
        if (pos[n - 1] == null) pos[n - 1] = if (n == 1) 0.0 else 1.0
        for (i in 1 until n) if (pos[i] != null && pos[i]!! < (pos.take(i).filterNotNull().maxOrNull() ?: 0.0)) pos[i] = pos.take(i).filterNotNull().max()
        var i = 0
        while (i < n) {
            if (pos[i] == null) {
                val start = i - 1; var end = i; while (pos[end] == null) end++
                for (k in i until end) pos[k] = pos[start]!! + (pos[end]!! - pos[start]!!) * (k - start) / (end - start)
                i = end
            }
            i++
        }
        val offs = DoubleArray(n) { pos[it]!! }
        val cols = IntArray(n) { stops[it].color }
        if (n == 1) return doubleArrayOf(0.0, 1.0) to intArrayOf(cols[0], cols[0])
        return offs to cols
    }

    // ------------------------------------------------------------------ transforms & filters
    fun transformMatrix(b: Box): DoubleArray? {
        val s = b.style
        if (s.transform.isEmpty() && s.translate.isEmpty()) return null
        return app.palladium.engine.paint.cssTransformMatrix(s, b.w, b.h, s.transformOriginX.resolve(b.w), s.transformOriginY.resolve(b.h))
    }

    private fun applyTransform(g: Gfx, b: Box) {
        val m = transformMatrix(b) ?: return
        g.concat(m[0], m[1], m[2], m[3], m[4], m[5])
    }

    private fun filterFns(f: String): List<Pair<String, String>> = if (f == "none") emptyList() else Scan.calls(f, dash = true).map { it.name to it.args.trim() }.toList()
    private fun amount(v: String, def: Double): Double = if (v.isEmpty()) def else if (v.endsWith("%")) (v.dropLast(1).toDoubleFast() ?: def * 100) / 100 else v.toDoubleFast() ?: def
    private fun filterOpacity(f: String): Double = filterFns(f).filter { it.first == "opacity" }.fold(1.0) { acc, p -> acc * amount(p.second, 1.0).coerceIn(0.0, 1.0) }
    private fun filterBlur(f: String): Double = filterFns(f).firstOrNull { it.first == "blur" }?.second?.removeSuffix("px")?.toDoubleFast() ?: 0.0
    private fun filterMatrix(f: String): FloatArray? {
        var m: FloatArray? = null
        fun mul(n: FloatArray) {
            val a = m ?: run { m = n; return }
            val r = FloatArray(20)
            for (i in 0..3) { for (j in 0..3) { var s = 0f; for (k in 0..3) s += n[i * 5 + k] * a[k * 5 + j]; r[i * 5 + j] = s }; var t = n[i * 5 + 4]; for (k in 0..3) t += n[i * 5 + k] * a[k * 5 + 4]; r[i * 5 + 4] = t }
            m = r
        }
        for ((name, arg) in filterFns(f)) {
            when (name) {
                "grayscale" -> { val v = amount(arg, 1.0).coerceIn(0.0, 1.0).toFloat(); val i = 1 - v
                    mul(floatArrayOf(0.2126f + 0.7874f * i, 0.7152f - 0.7152f * i, 0.0722f - 0.0722f * i, 0f, 0f, 0.2126f - 0.2126f * i, 0.7152f + 0.2848f * i, 0.0722f - 0.0722f * i, 0f, 0f, 0.2126f - 0.2126f * i, 0.7152f - 0.7152f * i, 0.0722f + 0.9278f * i, 0f, 0f, 0f, 0f, 0f, 1f, 0f)) }
                "sepia" -> { val v = amount(arg, 1.0).coerceIn(0.0, 1.0).toFloat(); val i = 1 - v
                    mul(floatArrayOf(0.393f + 0.607f * i, 0.769f - 0.769f * i, 0.189f - 0.189f * i, 0f, 0f, 0.349f - 0.349f * i, 0.686f + 0.314f * i, 0.168f - 0.168f * i, 0f, 0f, 0.272f - 0.272f * i, 0.534f - 0.534f * i, 0.131f + 0.869f * i, 0f, 0f, 0f, 0f, 0f, 1f, 0f)) }
                "brightness" -> { val v = amount(arg, 1.0).toFloat(); mul(floatArrayOf(v, 0f, 0f, 0f, 0f, 0f, v, 0f, 0f, 0f, 0f, 0f, v, 0f, 0f, 0f, 0f, 0f, 1f, 0f)) }
                "contrast" -> { val v = amount(arg, 1.0).toFloat(); val o = (0.5f - 0.5f * v) * 255; mul(floatArrayOf(v, 0f, 0f, 0f, o, 0f, v, 0f, 0f, o, 0f, 0f, v, 0f, o, 0f, 0f, 0f, 1f, 0f)) }
                "invert" -> { val v = amount(arg, 1.0).coerceIn(0.0, 1.0).toFloat(); val k = 1 - 2 * v; mul(floatArrayOf(k, 0f, 0f, 0f, v * 255, 0f, k, 0f, 0f, v * 255, 0f, 0f, k, 0f, v * 255, 0f, 0f, 0f, 1f, 0f)) }
                "saturate" -> { val v = amount(arg, 1.0).toFloat()
                    mul(floatArrayOf(0.213f + 0.787f * v, 0.715f - 0.715f * v, 0.072f - 0.072f * v, 0f, 0f, 0.213f - 0.213f * v, 0.715f + 0.285f * v, 0.072f - 0.072f * v, 0f, 0f, 0.213f - 0.213f * v, 0.715f - 0.715f * v, 0.072f + 0.928f * v, 0f, 0f, 0f, 0f, 0f, 1f, 0f)) }
                "hue-rotate" -> { val a = Math.toRadians(arg.removeSuffix("deg").toDoubleFast() ?: 0.0); val c = cos(a).toFloat(); val s = sin(a).toFloat()
                    mul(floatArrayOf(0.213f + c * 0.787f - s * 0.213f, 0.715f - c * 0.715f - s * 0.715f, 0.072f - c * 0.072f + s * 0.928f, 0f, 0f, 0.213f - c * 0.213f + s * 0.143f, 0.715f + c * 0.285f + s * 0.140f, 0.072f - c * 0.072f - s * 0.283f, 0f, 0f, 0.213f - c * 0.213f - s * 0.787f, 0.715f - c * 0.715f + s * 0.715f, 0.072f + c * 0.928f + s * 0.072f, 0f, 0f, 0f, 0f, 0f, 1f, 0f)) }
            }
        }
        return m
    }

    /**
     * The legacy `clip: rect(top, right, bottom, left)` of an absolutely positioned box, as x, y, w, h in its border box: sites hide
     * text for screen readers only with `position: absolute; clip: rect(0 0 0 0)` (NYT's "Skip to content" showed as "SK" without it).
     * `auto` is the box's own edge. Null if it doesn't apply (not absolute or fixed, or not a rect()).
     */
    private fun legacyClip(b: Box): DoubleArray? {
        if (b.style.position != "absolute" && b.style.position != "fixed") return null
        val v = b.style.clip.trim()
        if (!v.startsWith("rect(") || !v.endsWith(")")) return null
        val parts = v.substring(5, v.length - 1).split(',', ' ').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.size != 4) return null
        val u = UnitCtx(b.style.fontSize, 16.0, opts.viewportW, opts.viewportH)
        fun len(t: String, auto: Double) = if (t == "auto") auto else LenParser.parse(t, u)?.resolve(0.0) ?: auto
        val top = len(parts[0], 0.0); val right = len(parts[1], b.w); val bottom = len(parts[2], b.h); val left = len(parts[3], 0.0)
        return doubleArrayOf(left, top, max(0.0, right - left), max(0.0, bottom - top))
    }

    private fun clipPathFor(b: Box): PathData? {
        val v = b.style.clipPath.trim()
        val w = b.w; val h = b.h
        val u = UnitCtx(b.style.fontSize, 16.0, opts.viewportW, opts.viewportH)
        fun len(t: String, base: Double) = LenParser.parse(t, u)?.resolve(base) ?: 0.0
        return when {
            v.startsWith("inset(") -> { val a = TopLevel.splitSpace(v.substring(6, v.length - 1).substringBefore(" round")); val t = len(a.getOrElse(0) { "0" }, h); val r = len(a.getOrElse(1) { a.getOrElse(0) { "0" } }, w); val bo = len(a.getOrElse(2) { a.getOrElse(0) { "0" } }, h); val l = len(a.getOrElse(3) { a.getOrElse(1) { a.getOrElse(0) { "0" } } }, w); PathData().rect(l, t, w - l - r, h - t - bo) }
            v.startsWith("circle(") -> { val inner = v.substring(7, v.length - 1); val rS = inner.substringBefore(" at ").trim(); val at = if (inner.contains(" at ")) TopLevel.splitSpace(inner.substringAfter(" at ")) else listOf("50%", "50%")
                val r = if (rS.isEmpty() || rS == "closest-side") min(w, h) / 2 else len(rS, hypot(w, h) / sqrt(2.0)); PathData().ellipse(len(at[0], w), len(at.getOrElse(1) { "50%" }, h), r, r) }
            v.startsWith("ellipse(") -> { val inner = v.substring(8, v.length - 1); val rs = TopLevel.splitSpace(inner.substringBefore(" at ")); val at = if (inner.contains(" at ")) TopLevel.splitSpace(inner.substringAfter(" at ")) else listOf("50%", "50%")
                PathData().ellipse(len(at[0], w), len(at.getOrElse(1) { "50%" }, h), if (rs.isNotEmpty()) len(rs[0], w) else w / 2, if (rs.size > 1) len(rs[1], h) else h / 2) }
            v.startsWith("polygon(") -> { val p = PathData(); TopLevel.splitComma(v.substring(8, v.length - 1)).filter { !it.startsWith("nonzero") && !it.startsWith("evenodd") }.forEachIndexed { i, pt -> val xy = TopLevel.splitSpace(pt); val x = len(xy[0], w); val y = len(xy.getOrElse(1) { "0" }, h); if (i == 0) p.moveTo(x, y) else p.lineTo(x, y) }; p.close() }
            else -> null
        }
    }

    // ------------------------------------------------------------------ replaced elements & controls
    private fun paintReplaced(g: Gfx, r: ReplacedBox) {
        val s = r.style
        if (s.visibility != "visible") return
        val cx = r.bl + r.pl; val cy = r.bt + r.pt; val cw = r.contentW; val ch = r.contentH
        val e = r.element
        when (r.kind) {
            ReplacedKind.IMAGE -> {
                val url = r.imageUrl ?: e?.getAttribute("src")?.let { UrlUtil.resolve(tree.doc.url, it.trim()) }
                val svg = url?.let { host.svgImage(it) }
                if (svg != null) {
                    val svgViewport = svgFixedSize(svg)
                    drawObjectFit(g, r, svgViewport, cx, cy, cw, ch) { dx, dy, dw, dh ->
                        g.save()
                        g.clipRect(cx, cy, cw, ch)
                        g.clipRect(dx, dy, dw, dh)
                        SvgPainter(measurer, host, tree.doc.url, tree.styles).paint(g, svg, dx, dy, dw, dh, imageViewport = svgViewport)
                        g.restore()
                    }
                    return
                }
                val img = url?.let { host.image(it) } ?: r.image?.handle?.takeIf { it !is Element }
                if (img != null) {
                    val sz = g.imageSize(img) ?: return
                    drawObjectFit(g, r, sz, cx, cy, cw, ch) { dx, dy, dw, dh -> g.save(); g.clipRect(cx, cy, cw, ch); g.drawImage(img, 0.0, 0.0, sz.first, sz.second, dx, dy, dw, dh); g.restore() }
                } else if (!r.alt.isNullOrEmpty() && cw > 20 && ch > 12) {
                    g.save(); g.clipRect(cx, cy, cw, ch)
                    g.strokePath(PathData().rect(cx + 0.5, cy + 0.5, cw - 1, ch - 1), Paint.Solid(0xFFC0C0C0.toInt()), Stroke(1.0))
                    g.drawText(r.alt!!, cx + 3, cy + measurer.ascent(fontOf(s)) + 2, fontOf(s), s.color)
                    g.restore()
                }
            }
            ReplacedKind.SVG -> { g.save(); g.clipRect(cx, cy, cw, ch); SvgPainter(measurer, host, tree.doc.url, tree.styles).paint(g, e!!, cx, cy, cw, ch); g.restore() }
            ReplacedKind.CANVAS -> { val c = host.canvas(e!!); if (c != null) { val sz = g.imageSize(c) ?: return; g.drawImage(c, 0.0, 0.0, sz.first, sz.second, cx, cy, cw, ch) } }
            ReplacedKind.VIDEO -> paintVideo(g, r, cx, cy, cw, ch)
            ReplacedKind.AUDIO -> paintAudio(g, r, cx, cy, cw, ch)
            ReplacedKind.IFRAME, ReplacedKind.OBJECT -> paintFrameBox(g, r)
            ReplacedKind.INPUT -> paintInput(g, r)
            ReplacedKind.TEXTAREA -> paintTextArea(g, r)
            ReplacedKind.SELECT -> paintSelect(g, r)
            ReplacedKind.PROGRESS, ReplacedKind.METER -> {
                val v = e?.getAttribute("value")?.toDoubleFast()
                val max = e?.getAttribute("max")?.toDoubleFast() ?: 1.0
                val mn = if (r.kind == ReplacedKind.METER) e?.getAttribute("min")?.toDoubleFast() ?: 0.0 else 0.0
                val frac = if (v == null) 0.0 else ((v - mn) / (max - mn)).coerceIn(0.0, 1.0)
                val rad = DoubleArray(8) { ch / 2 }
                g.fillPath(PathData().rrect(cx, cy, cw, ch, rad), Paint.Solid(0xFFE6E6E6.toInt()))
                if (frac > 0) { g.save(); g.clipPath(PathData().rrect(cx, cy, cw, ch, rad)); g.fillRect(cx, cy, cw * frac, ch, if (r.kind == ReplacedKind.METER) 0xFF2EA043.toInt() else (s.accentColor ?: 0xFF1A73E8.toInt())); g.restore() }
            }
        }
    }

    /** An iframe's (or object's) document, clipped to the content box, with the origin at its corner; hit testing goes through here too. */
    private fun paintFrameBox(g: Gfx, r: ReplacedBox) {
        val e = r.element ?: return
        val cx = r.bl + r.pl; val cy = r.bt + r.pt
        g.save(); g.clipRect(cx, cy, r.contentW, r.contentH); g.translate(cx, cy)
        host.paintFrame(e, g, r.contentW, r.contentH, opts)
        g.restore()
    }


    // ------------------------------------------------------------------ <video> and <audio>
    private val controlFont = FontSpec(listOf("sans-serif"), 12.0, 400, false)

    private fun controlLayout(cw: Double, ch: Double, audio: Boolean, st: MediaElementState?): MediaControls.Layout {
        val duration = st?.duration ?: 0.0
        return MediaControls.layout(cw, ch, audio, duration.isFinite() && duration >= 3600)
    }

    private fun videoPlayOverlay(cw: Double, ch: Double, st: MediaElementState, frame: VideoFrame?): MediaControls.Rect? {
        if (!st.paused || (frame == null && st.errorCode != 0) || (frame != null && st.currentTime != 0.0)) return null
        return MediaControls.videoPlayOverlay(cw, ch)
    }

    private fun hitMediaControls(g: Gfx, box: ReplacedBox) {
        val e = box.element ?: return
        if (!e.hasAttribute("controls")) return
        val cx = box.bl + box.pl
        val cy = box.bt + box.pt
        val cw = box.contentW
        val ch = box.contentH
        val audio = box.kind == ReplacedKind.AUDIO
        val st = host.media(e, false)
        val overlay = if (!audio && st != null) videoPlayOverlay(cw, ch, st, st.frame()) else null
        g.save()
        g.clipRect(cx, cy, cw, ch)
        controlHits(g, e, cx, cy, cw, ch, controlLayout(cw, ch, audio, st), overlay)
        g.restore()
    }

    /** Hit areas of the native controls, on top of the element's own box (the hit test turns the one under the point into a MediaHit). */
    private fun controlHits(g: Gfx, e: Element, cx: Double, cy: Double, cw: Double, ch: Double, l: MediaControls.Layout, overlay: MediaControls.Rect? = null) {
        fun area(rc: MediaControls.Rect, kind: MediaControls.Kind) =
            g.hitArea(cx + rc.x, cy + rc.y, rc.w, rc.h, MediaControlTarget(e, kind, cx + rc.x, rc.w))
        g.hitArea(cx, cy, cw, ch, MediaControlTarget(e, MediaControls.Kind.SURFACE))
        area(l.play, MediaControls.Kind.PLAY)
        if (l.seek.w > 12) area(l.seek, MediaControls.Kind.SEEK)
        l.mute?.let { area(it, MediaControls.Kind.MUTE) }
        overlay?.let { area(it, MediaControls.Kind.PLAY) }
    }

    private fun paintVideo(g: Gfx, r: ReplacedBox, cx: Double, cy: Double, cw: Double, ch: Double) {
        val e = r.element
        val st = if (e != null) host.media(e, true) else null
        val frame = st?.frame()
        g.save(); g.clipRect(cx, cy, cw, ch)
        if (frame != null && frame.width > 0 && frame.height > 0) {
            g.fillRect(cx, cy, cw, ch, Color.BLACK)
            val sz = frame.width.toDouble() to frame.height.toDouble()
            drawObjectFit(g, r, sz, cx, cy, cw, ch) { dx, dy, dw, dh -> g.drawImage(frame.handle, 0.0, 0.0, sz.first, sz.second, dx, dy, dw, dh) }
        } else {
            val poster = e?.getAttribute("poster")?.let { host.image(UrlUtil.resolve(tree.doc.url, it)) }
            val psz = poster?.let { g.imageSize(it) }   // null for a Gfx that cannot size images (hit testing) or a handle it does not know
            if (poster != null && psz != null) { g.fillRect(cx, cy, cw, ch, Color.BLACK); drawObjectFit(g, r, psz, cx, cy, cw, ch) { dx, dy, dw, dh -> g.drawImage(poster, 0.0, 0.0, psz.first, psz.second, dx, dy, dw, dh) } }
            else g.fillRect(cx, cy, cw, ch, Color.BLACK)
        }
        if (st == null) {
            // no player on this platform: the old look, a play button that does nothing
            val tri = PathData().moveTo(cx + cw / 2 - 12, cy + ch / 2 - 15).lineTo(cx + cw / 2 + 16, cy + ch / 2).lineTo(cx + cw / 2 - 12, cy + ch / 2 + 15).close()
            g.fillPath(PathData().ellipse(cx + cw / 2, cy + ch / 2, 28.0, 28.0), Paint.Solid(0x99000000.toInt())); g.fillPath(tri, Paint.Solid(Color.WHITE))
        } else {
            if (st.errorCode != 0 && frame == null) {
                val msg = "This video can't be played"
                g.drawText(msg, cx + (cw - measurer.width(msg, controlFont)) / 2, cy + ch / 2, controlFont, Color.WHITE)
            }
            if (e != null && e.hasAttribute("controls")) {
                val overlay = videoPlayOverlay(cw, ch, st, frame)
                val l = controlLayout(cw, ch, audio = false, st)
                drawControls(g, st, cx, cy, ch, l, audio = false)
                overlay?.let { drawVideoPlayOverlay(g, cx, cy, it) }
                controlHits(g, e, cx, cy, cw, ch, l, overlay)
            }
        }
        g.restore()
    }

    private fun drawVideoPlayOverlay(g: Gfx, cx: Double, cy: Double, overlay: MediaControls.Rect) {
        val radius = overlay.w / 2
        if (radius <= 0) return
        val x = cx + overlay.x + radius
        val y = cy + overlay.y + radius
        val scale = radius / 28
        val triangle = PathData().moveTo(x - 10 * scale, y - 14 * scale).lineTo(x + 16 * scale, y).lineTo(x - 10 * scale, y + 14 * scale).close()
        g.fillPath(PathData().ellipse(x, y, radius, radius), Paint.Solid(0x99000000.toInt()))
        g.fillPath(triangle, Paint.Solid(Color.WHITE))
    }

    private fun paintAudio(g: Gfx, r: ReplacedBox, cx: Double, cy: Double, cw: Double, ch: Double) {
        val e = r.element
        val st = if (e != null) host.media(e, true) else null
        if (st == null) {
            g.fillPath(PathData().rrect(cx, cy, cw, ch, DoubleArray(8) { ch / 2 }), Paint.Solid(0xFFF1F3F4.toInt())); g.fillPath(PathData().moveTo(cx + 20, cy + ch / 2 - 7).lineTo(cx + 32, cy + ch / 2).lineTo(cx + 20, cy + ch / 2 + 7).close(), Paint.Solid(Color.BLACK))
            return
        }
        g.save(); g.clipPath(PathData().rrect(cx, cy, cw, ch, DoubleArray(8) { ch / 2 }))
        g.fillRect(cx, cy, cw, ch, 0xFFF1F3F4.toInt())
        val l = controlLayout(cw, ch, audio = true, st)
        drawControls(g, st, cx, cy, ch, l, audio = true)
        if (e != null && e.hasAttribute("controls")) controlHits(g, e, cx, cy, cw, ch, l)
        g.restore()
    }

    private fun drawControls(g: Gfx, st: MediaElementState, cx: Double, cy: Double, ch: Double, l: MediaControls.Layout, audio: Boolean) {
        val fg = if (audio) 0xFF202124.toInt() else Color.WHITE
        fun withAlpha(c: Int, a: Double) = (c and 0xFFFFFF) or ((((c ushr 24) and 0xFF) * a).toInt().coerceIn(0, 255) shl 24)
        if (!audio) {
            val barTop = cy + l.bar.y - 16
            g.fillPath(PathData().rect(cx, barTop, l.bar.w, ch - (barTop - cy)), Paint.Linear(0.0, barTop, 0.0, barTop + ch - (barTop - cy), doubleArrayOf(0.0, 1.0), intArrayOf(0x00000000, 0xB3000000.toInt()), false))
        }
        // play / pause
        val px = cx + l.play.x; val py = cy + l.play.y
        if (st.paused) g.fillPath(PathData().moveTo(px + 6, py + 3).lineTo(px + 20, py + 12).lineTo(px + 6, py + 21).close(), Paint.Solid(fg))
        else { g.fillRect(px + 5, py + 3, 5.0, 18.0, fg); g.fillRect(px + 14, py + 3, 5.0, 18.0, fg) }
        val dur = st.duration; val cur = st.currentTime
        l.time?.let { t -> val text = MediaControls.format(cur) + " / " + MediaControls.format(dur); g.drawText(text, cx + t.x, cy + t.y + 17, controlFont, fg) }
        // seek bar: buffered, played, thumb
        val sx = cx + l.seek.x; val sy = cy + l.seek.y + l.seek.h / 2; val sw = l.seek.w
        if (sw > 12) {
            g.fillPath(PathData().rrect(sx, sy - 2, sw, 4.0, DoubleArray(8) { 2.0 }), Paint.Solid(withAlpha(fg, 0.3)))
            if (dur.isFinite() && dur > 0) {
                val b = st.buffered().lastOrNull { cur >= it[0] - 0.5 && cur <= it[1] + 0.5 }?.get(1) ?: 0.0
                if (b > 0) g.fillPath(PathData().rrect(sx, sy - 2, sw * (b / dur).coerceIn(0.0, 1.0), 4.0, DoubleArray(8) { 2.0 }), Paint.Solid(withAlpha(fg, 0.5)))
                val f = (cur / dur).coerceIn(0.0, 1.0)
                g.fillPath(PathData().rrect(sx, sy - 2, sw * f, 4.0, DoubleArray(8) { 2.0 }), Paint.Solid(fg))
                g.fillPath(PathData().ellipse(sx + sw * f, sy, 6.0, 6.0), Paint.Solid(fg))
            }
        }
        // mute: a speaker, with waves or a slash
        l.mute?.let { m ->
            val mx = cx + m.x; val my = cy + m.y
            g.fillPath(PathData().moveTo(mx + 4, my + 9).lineTo(mx + 8, my + 9).lineTo(mx + 13, my + 5).lineTo(mx + 13, my + 19).lineTo(mx + 8, my + 15).lineTo(mx + 4, my + 15).close(), Paint.Solid(fg))
            if (st.muted || st.volume == 0.0) g.strokePath(PathData().moveTo(mx + 16, my + 8).lineTo(mx + 22, my + 16).moveTo(mx + 22, my + 8).lineTo(mx + 16, my + 16), Paint.Solid(fg), Stroke(2.0, "round"))
            else g.strokePath(PathData().moveTo(mx + 16, my + 8).quadTo(mx + 20, my + 12, mx + 16, my + 16).moveTo(mx + 18, my + 5).quadTo(mx + 25, my + 12, mx + 18, my + 19), Paint.Solid(fg), Stroke(1.8, "round"))
        }
    }

    private inline fun drawObjectFit(g: Gfx, r: ReplacedBox, sz: Pair<Double, Double>?, cx: Double, cy: Double, cw: Double, ch: Double, draw: (Double, Double, Double, Double) -> Unit) {
        val s = r.style
        if (sz == null || sz.first <= 0 || sz.second <= 0) { draw(cx, cy, cw, ch); return }
        var dw = cw; var dh = ch
        when (s.objectFit) {
            "contain" -> { val k = min(cw / sz.first, ch / sz.second); dw = sz.first * k; dh = sz.second * k }
            "cover" -> { val k = max(cw / sz.first, ch / sz.second); dw = sz.first * k; dh = sz.second * k }
            "none" -> { dw = sz.first; dh = sz.second }
            "scale-down" -> { val k = min(1.0, min(cw / sz.first, ch / sz.second)); dw = sz.first * k; dh = sz.second * k }
        }
        val dx = cx + s.objectPositionX.resolve(cw - dw); val dy = cy + s.objectPositionY.resolve(ch - dh)
        draw(dx, dy, dw, dh)
    }

    private fun accent(s: ComputedStyle) = s.accentColor ?: 0xFF1A73E8.toInt()

    private fun paintInput(g: Gfx, r: ReplacedBox) {
        val e = r.element!!; val s = r.style; val font = fontOf(s)
        val type = (e.getAttribute("type") ?: "text").lowercase()
        val cx = r.bl + r.pl; val cy = r.bt + r.pt; val cw = r.contentW; val ch = r.contentH
        val focused = opts.focus === e
        if (focused && opts.hideFocusedControl && type !in setOf("checkbox", "radio", "button", "submit", "reset", "image", "range", "color", "file")) return
        when (type) {
            "checkbox" -> {
                val checked = e.checked ?: e.hasAttribute("checked")
                val sz = min(cw, ch); val x = cx + (cw - sz) / 2; val y = cy + (ch - sz) / 2
                val rad = DoubleArray(8) { 2.0 }
                if (checked) {
                    g.fillPath(PathData().rrect(x, y, sz, sz, rad), Paint.Solid(accent(s)))
                    g.strokePath(PathData().moveTo(x + sz * 0.22, y + sz * 0.52).lineTo(x + sz * 0.42, y + sz * 0.72).lineTo(x + sz * 0.78, y + sz * 0.3), Paint.Solid(Color.WHITE), Stroke(max(1.5, sz / 8), "round", "round"))
                } else {
                    g.fillPath(PathData().rrect(x, y, sz, sz, rad), Paint.Solid(Color.WHITE))
                    g.strokePath(PathData().rrect(x + 0.5, y + 0.5, sz - 1, sz - 1, rad), Paint.Solid(0xFF767676.toInt()), Stroke(1.0))
                }
            }
            "radio" -> {
                val checked = e.checked ?: e.hasAttribute("checked")
                val sz = min(cw, ch); val x = cx + cw / 2; val y = cy + ch / 2
                g.fillPath(PathData().ellipse(x, y, sz / 2, sz / 2), Paint.Solid(Color.WHITE))
                g.strokePath(PathData().ellipse(x, y, sz / 2 - 0.5, sz / 2 - 0.5), Paint.Solid(if (checked) accent(s) else 0xFF767676.toInt()), Stroke(1.0))
                if (checked) g.fillPath(PathData().ellipse(x, y, sz / 4, sz / 4), Paint.Solid(accent(s)))
            }
            "range" -> {
                val min = e.getAttribute("min")?.toDoubleFast() ?: 0.0; val max = e.getAttribute("max")?.toDoubleFast() ?: 100.0
                val v = (e.formValue ?: e.getAttribute("value"))?.toDoubleFast() ?: ((min + max) / 2)
                val f = ((v - min) / (max - min)).coerceIn(0.0, 1.0)
                val ty = cy + ch / 2
                g.fillPath(PathData().rrect(cx, ty - 2, cw, 4.0, DoubleArray(8) { 2.0 }), Paint.Solid(0xFFD0D0D0.toInt()))
                g.fillPath(PathData().rrect(cx, ty - 2, cw * f, 4.0, DoubleArray(8) { 2.0 }), Paint.Solid(accent(s)))
                g.fillPath(PathData().ellipse(cx + cw * f, ty, 8.0, 8.0), Paint.Solid(accent(s)))
            }
            "color" -> { g.fillRect(cx + 2, cy + 2, cw - 4, ch - 4, Color.parse(e.formValue ?: e.getAttribute("value") ?: "#000000") ?: Color.BLACK) }
            "button", "submit", "reset", "image" -> {
                if (type == "image") { val src = e.getAttribute("src")?.let { host.image(UrlUtil.resolve(tree.doc.url, it)) }; if (src != null) { val sz = g.imageSize(src); if (sz != null) g.drawImage(src, 0.0, 0.0, sz.first, sz.second, cx, cy, cw, ch) }; return }
                val label = e.getAttribute("value") ?: when (type) { "submit" -> "Submit"; "reset" -> "Reset"; else -> "" }
                val tw = measurer.width(label, font)
                g.save(); g.clipRect(r.bl, r.bt, r.w - r.bl - r.br, r.h - r.bt - r.bb)
                g.drawText(label, cx + (cw - tw) / 2, cy + (ch - (measurer.ascent(font) + measurer.descent(font))) / 2 + measurer.ascent(font), font, s.color, s.letterSpacing)
                g.restore()
            }
            "file" -> { g.drawText("Choose File  No file chosen", cx, cy + measurer.ascent(font), font, s.color) }
            else -> {
                var value = e.formValue ?: e.getAttribute("value") ?: ""
                val placeholder = e.getAttribute("placeholder")
                if (type == "password") value = "•".repeat(value.length)
                val showPh = value.isEmpty() && placeholder != null
                val text = if (showPh) placeholder!! else value
                val color = if (showPh) 0xFF757575.toInt() else s.color
                g.save(); g.clipRect(cx, r.bt, cw, r.h - r.bt - r.bb)
                val baseline = cy + (ch - (measurer.ascent(font) + measurer.descent(font))) / 2 + measurer.ascent(font)
                val tw = measurer.width(value, font)
                val shift = if (focused && tw > cw - 2) tw - cw + 2 else 0.0
                g.drawText(text, cx - shift, baseline, font, color, s.letterSpacing)
                if (focused && opts.caretOn) g.fillRect(cx - shift + (if (showPh) 0.0 else tw), baseline - measurer.ascent(font), 1.0, measurer.ascent(font) + measurer.descent(font), s.caretColor ?: s.color)
                g.restore()
            }
        }
        if (focused && type !in setOf("checkbox", "radio")) g.strokePath(PathData().rrect(-1.0, -1.0, r.w + 2, r.h + 2, DoubleArray(8) { 3.0 }), Paint.Solid(accent(s)), Stroke(2.0))
    }

    private fun paintTextArea(g: Gfx, r: ReplacedBox) {
        val e = r.element!!; val s = r.style; val font = fontOf(s)
        if (opts.hideFocusedControl && opts.focus === e) return
        val cx = r.bl + r.pl; val cy = r.bt + r.pt; val cw = r.contentW; val ch = r.contentH
        val value = e.formValue ?: e.textContent
        val placeholder = e.getAttribute("placeholder")
        val showPh = value.isEmpty() && placeholder != null
        val text = if (showPh) placeholder!! else value
        g.save(); g.clipRect(cx, cy, cw, ch)
        val lh = s.lineHeightPx
        var y = cy + measurer.ascent(font) + (lh - measurer.ascent(font) - measurer.descent(font)) / 2
        val lines = wrapText(text, font, cw)
        // A short textarea can still display part of its last line.
        val visibleLines = (ch / lh).toInt().coerceAtLeast(1)
        val startLine = if (opts.focus === e) max(0, lines.size - visibleLines) else 0
        var lastX = cx; var lastY = y
        for (ln in lines.drop(startLine)) { g.drawText(ln, cx, y, font, if (showPh) 0xFF757575.toInt() else s.color); lastX = cx + measurer.width(ln, font); lastY = y; y += lh }
        if (opts.focus === e && opts.caretOn) g.fillRect(if (showPh) cx else lastX, lastY - measurer.ascent(font), 1.0, measurer.ascent(font) + measurer.descent(font), s.color)
        g.restore()
        if (opts.focus === e) g.strokePath(PathData().rrect(-1.0, -1.0, r.w + 2, r.h + 2, DoubleArray(8) { 3.0 }), Paint.Solid(accent(s)), Stroke(2.0))
    }

    fun wrapText(text: String, font: FontSpec, width: Double): List<String> {
        val out = ArrayList<String>()
        for (para in text.split('\n')) {
            var line = StringBuilder()
            for (word in para.split(' ')) {
                val cand = if (line.isEmpty()) word else "$line $word"
                if (measurer.width(cand, font) > width && line.isNotEmpty()) { out.add(line.toString()); line = StringBuilder(word) } else { line = StringBuilder(cand) }
            }
            out.add(line.toString())
        }
        return out
    }

    private fun paintSelect(g: Gfx, r: ReplacedBox) {
        val e = r.element!!; val s = r.style; val font = fontOf(s)
        val cx = r.bl + r.pl; val cy = r.bt + r.pt; val cw = r.contentW; val ch = r.contentH
        val opts2 = e.descendants().filter { it.isHtml("option") }.toList()
        val multi = e.hasAttribute("multiple") || (e.getAttribute("size")?.toIntOrNull() ?: 1) > 1
        if (multi) {
            g.save(); g.clipRect(cx, cy, cw, ch)
            var y = cy
            val lh = s.lineHeightPx + 2
            for ((i, o) in opts2.withIndex()) {
                val sel = o.checked ?: o.hasAttribute("selected")
                if (sel) g.fillRect(cx, y, cw, lh, 0xFFCCE0FF.toInt())
                g.drawText(o.textContent.trim(), cx + 4, y + measurer.ascent(font) + 1, font, s.color); y += lh
            }
            g.restore(); return
        }
        val idx = e.selectedIndex ?: opts2.indexOfFirst { it.hasAttribute("selected") }.let { if (it < 0) 0 else it }
        val label = opts2.getOrNull(idx)?.textContent?.trim()?.let { Scan.collapseWs(it) } ?: ""
        g.save(); g.clipRect(cx, cy, cw - 16, ch)
        g.drawText(label, cx + 4, cy + (ch - (measurer.ascent(font) + measurer.descent(font))) / 2 + measurer.ascent(font), font, s.color)
        g.restore()
        val ax = cx + cw - 12; val ay = cy + ch / 2
        g.fillPath(PathData().moveTo(ax - 4, ay - 2).lineTo(ax + 4, ay - 2).lineTo(ax, ay + 3).close(), Paint.Solid(s.color))
    }

    private fun paintScrollbars(g: Gfx, b: Box) {
        if (b !is BlockBox || !b.style.clipsOverflow) return
        val el = b.element ?: return
        val viewH = b.h - b.bt - b.bb; val contentH = b.scrollH
        if ((b.style.overflowY == "auto" || b.style.overflowY == "scroll") && contentH > viewH + 1) {
            val th = max(20.0, viewH * viewH / contentH)
            val ty = b.bt + (viewH - th) * (el.scrollTop / max(1.0, contentH - viewH))
            g.fillPath(PathData().rrect(b.w - b.br - 5, ty, 3.0, th, DoubleArray(8) { 1.5 }), Paint.Solid(0x66000000))
        }
    }
}

/** The matrix of [s]'s `translate` and `transform` about the point ([ox], [oy]) (percentages resolve against [w] x [h]); shared with SVG shapes ([SvgPainter]). */
fun cssTransformMatrix(s: ComputedStyle, w: Double, h: Double, ox: Double, oy: Double): DoubleArray {
    var m = doubleArrayOf(1.0, 0.0, 0.0, 1.0, ox, oy)
    fun mul(n: DoubleArray) { val a = m; m = doubleArrayOf(a[0] * n[0] + a[2] * n[1], a[1] * n[0] + a[3] * n[1], a[0] * n[2] + a[2] * n[3], a[1] * n[2] + a[3] * n[3], a[0] * n[4] + a[2] * n[5] + a[4], a[1] * n[4] + a[3] * n[5] + a[5]) }
    for (t in s.translate + s.transform) {
        val a = t.args; val ang = t.angles
        when (t.name) {
            "translate", "translate3d" -> mul(doubleArrayOf(1.0, 0.0, 0.0, 1.0, a.getOrNull(0)?.resolve(w) ?: 0.0, a.getOrNull(1)?.resolve(h) ?: 0.0))
            "translatex" -> mul(doubleArrayOf(1.0, 0.0, 0.0, 1.0, a.getOrNull(0)?.resolve(w) ?: 0.0, 0.0))
            "translatey" -> mul(doubleArrayOf(1.0, 0.0, 0.0, 1.0, 0.0, a.getOrNull(0)?.resolve(h) ?: 0.0))
            "scale", "scale3d" -> { val sx = a.getOrNull(0)?.resolve(0.0) ?: 1.0; val sy = a.getOrNull(1)?.resolve(0.0) ?: sx; mul(doubleArrayOf(sx, 0.0, 0.0, sy, 0.0, 0.0)) }
            "scalex" -> mul(doubleArrayOf(a.getOrNull(0)?.resolve(0.0) ?: 1.0, 0.0, 0.0, 1.0, 0.0, 0.0))
            "scaley" -> mul(doubleArrayOf(1.0, 0.0, 0.0, a.getOrNull(0)?.resolve(0.0) ?: 1.0, 0.0, 0.0))
            "rotate", "rotatez" -> { val r = Math.toRadians(ang.firstOrNull() ?: 0.0); mul(doubleArrayOf(cos(r), sin(r), -sin(r), cos(r), 0.0, 0.0)) }
            "rotatex" -> { val r = Math.toRadians(ang.firstOrNull() ?: 0.0); mul(doubleArrayOf(1.0, 0.0, 0.0, cos(r), 0.0, 0.0)) }
            "rotatey" -> { val r = Math.toRadians(ang.firstOrNull() ?: 0.0); mul(doubleArrayOf(cos(r), 0.0, 0.0, 1.0, 0.0, 0.0)) }
            "skew" -> { val ax = Math.toRadians(ang.getOrNull(0) ?: 0.0); val ay = Math.toRadians(ang.getOrNull(1) ?: 0.0); mul(doubleArrayOf(1.0, tan(ay), tan(ax), 1.0, 0.0, 0.0)) }
            "skewx" -> mul(doubleArrayOf(1.0, 0.0, tan(Math.toRadians(ang.firstOrNull() ?: 0.0)), 1.0, 0.0, 0.0))
            "skewy" -> mul(doubleArrayOf(1.0, tan(Math.toRadians(ang.firstOrNull() ?: 0.0)), 0.0, 1.0, 0.0, 0.0))
            "matrix" -> if (a.size >= 6) mul(DoubleArray(6) { a[it].resolve(0.0) })
            "matrix3d" -> if (a.size >= 16) mul(doubleArrayOf(a[0].resolve(0.0), a[1].resolve(0.0), a[4].resolve(0.0), a[5].resolve(0.0), a[12].resolve(0.0), a[13].resolve(0.0)))
        }
    }
    mul(doubleArrayOf(1.0, 0.0, 0.0, 1.0, -ox, -oy))
    return m
}
