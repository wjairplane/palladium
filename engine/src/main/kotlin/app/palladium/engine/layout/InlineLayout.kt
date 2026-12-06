package app.palladium.engine.layout

import app.palladium.engine.css.*
import kotlin.math.*

internal const val T_WORD = 0
internal const val T_SPACE = 1
internal const val T_OPEN = 2
internal const val T_CLOSE = 3
internal const val T_ATOMIC = 4
internal const val T_NEWLINE = 5
internal const val T_FLOAT = 6
internal const val T_ABS = 7
internal const val T_TAB = 8

internal class Tok(
    val kind: Int, var w: Double, val box: Box?, val text: String?, val style: ComputedStyle,
    val owner: InlineBox?,           // innermost inline box containing this token (null = block container)
    val breakAfter: Boolean = false, val wrap: Boolean = true, val collapsible: Boolean = false,
) {
    var ascent = 0.0; var descent = 0.0   // inline-level extents around the token's own baseline
    var dy = 0.0                         // baseline shift (down positive)
    var x = 0.0
    var textBox: TextBox? = null
    var chars = 0
    var first = true; var last = true   // for open/close: whether edges apply
}

/** Build token stream for inline content of [box]. */
internal fun LayoutEngine.tokenize(box: BlockBox, contentW: Double, layoutAtomics: Boolean): ArrayList<Tok> {
    val out = ArrayList<Tok>()
    var prevSpace = true
    fun visit(b: Box, owner: InlineBox?) {
        when (b) {
            is TextBox -> {
                val st = b.style
                val ws = st.whiteSpace
                val font = fontOf(st)
                val text = TextUtil.transform(b.text, st.textTransform)
                val spaceW = measurer.width(" ", font) + st.wordSpacing + st.letterSpacing
                val collapsible = !TextUtil.preservesSpaces(ws)
                val wrap = TextUtil.wraps(ws)
                val pieces = TextUtil.pieces(text, ws, st.wordBreak, st.overflowWrap)
                for (p in pieces) {
                    when {
                        p.isNewline -> { out.add(Tok(T_NEWLINE, 0.0, b, null, st, owner)); prevSpace = true }
                        p.isTab -> { out.add(Tok(T_TAB, spaceW * st.tabSize, b, "\t", st, owner, p.breakAfter, wrap).also { it.textBox = b }); prevSpace = false }
                        p.isSpace -> {
                            if (collapsible && prevSpace) continue
                            out.add(Tok(T_SPACE, spaceW, b, " ", st, owner, p.breakAfter && wrap, wrap, collapsible).also { it.textBox = b })
                            prevSpace = collapsible
                        }
                        else -> {
                            val w = measurer.width(p.text, font) + st.letterSpacing * p.text.length
                            out.add(Tok(T_WORD, w, b, p.text, st, owner, p.breakAfter && wrap, wrap).also { it.textBox = b; it.chars = p.text.length })
                            prevSpace = false
                        }
                    }
                }
            }
            is BreakBox -> { out.add(Tok(T_NEWLINE, 0.0, b, null, b.style, owner)); prevSpace = true }
            is InlineBox -> {
                resolveBox(b, contentW)
                val st = b.style
                val o = Tok(T_OPEN, if (b.openStart) 0.0 else b.ml + b.bl + b.pl, b, null, st, owner)
                o.first = !b.openStart
                out.add(o)
                for (c in b.children) visit(c, b)
                val c = Tok(T_CLOSE, if (b.openEnd) 0.0 else b.mr + b.br + b.pr, b, null, st, owner)
                c.last = !b.openEnd
                out.add(c)
            }
            else -> {
                if (b.isOutOfFlow) { out.add(Tok(T_ABS, 0.0, b, null, b.style, owner)); return }
                if (b.isFloat) { out.add(Tok(T_FLOAT, 0.0, b, null, b.style, owner)); return }
                // atomic inline
                resolveBox(b, contentW)
                if (b is ReplacedBox) sizeReplaced(b, contentW)
                else if (b is BlockBox && layoutAtomics) layoutBlock(b, contentW, FloatCtx(), 0.0, 0.0, forceBfc = true, shrink = true)
                val ow = if (layoutAtomics || b is ReplacedBox) b.w + b.ml + b.mr else 0.0
                out.add(Tok(T_ATOMIC, ow, b, null, b.style, owner, true, true))
                prevSpace = false
            }
        }
    }
    for (c in box.children) visit(c, null)
    nToks += out.size
    return out
}

internal fun LayoutEngine.inlineIntrinsic(box: BlockBox, min: Boolean): Double {
    nIntrinsic++
    val toks = tokenizeForIntrinsic(box)
    var best = 0.0; var cur = 0.0
    var firstLine = true
    for (t in toks) {
        when (t.kind) {
            T_NEWLINE -> { best = max(best, cur); cur = 0.0 }
            T_WORD, T_ATOMIC, T_TAB -> {
                if (min) { if (t.kind == T_ATOMIC || t.wrap) { best = max(best, cur + 0.0).let { max(it, t.w) }; if (!t.wrap) cur += t.w else cur = if (t.breakAfter) 0.0 else cur + t.w; if (t.kind == T_ATOMIC) cur = 0.0; if (t.wrap && !t.breakAfter && t.kind == T_WORD) { best = max(best, cur) } }
                  else cur += t.w }
                else cur += t.w
                if (min && t.kind == T_WORD && !t.wrap) best = max(best, cur)
            }
            T_SPACE -> {
                if (min) { if (t.wrap) { best = max(best, cur); cur = 0.0 } else cur += t.w } else cur += t.w
            }
            T_OPEN, T_CLOSE -> cur += t.w
            T_FLOAT -> { val fb = t.box!!; val fw = if (min) outerMin(fb) else outerMax(fb); if (min) best = max(best, fw) else { cur += fw } }
            else -> {}
        }
    }
    best = max(best, cur)
    // text-indent
    val ind = box.style.textIndent
    if (ind is Len.Abs && ind.pct == 0.0 && !min) best += ind.px
    return best
}

private fun LayoutEngine.tokenizeForIntrinsic(box: BlockBox): List<Tok> {
    val toks = tokenize(box, 0.0, false)
    for (t in toks) if (t.kind == T_ATOMIC) {
        val b = t.box!!
        t.w = outerMaxOrMin(b)
    }
    return toks
}
private fun LayoutEngine.outerMaxOrMin(b: Box): Double = outerMax(b)

internal fun LayoutEngine.layoutInlineContent(box: BlockBox, contentW: Double, bfc: FloatCtx, bfcX: Double, bfcY: Double, ownBfc: Boolean): Double {
    val s = box.style
    nInline++
    val toks = tokenize(box, contentW, true)
    for (t in toks) if (t.kind == T_OPEN && t.box!!.style.isPositioned) inlineContainer[t.box as InlineBox] = box
    val lines = ArrayList<LineBox>()
    box.lines = lines
    var y = 0.0
    val strutFont = fontOf(s)
    val strutLH = s.lineHeightPx
    val strutAsc = measurer.ascent(strutFont); val strutDesc = measurer.descent(strutFont)
    val strutHL = (strutLH - (strutAsc + strutDesc)) / 2
    val indent = s.textIndent.resolve(contentW)
    var first = true
    var i = 0
    val openStack = ArrayList<InlineBox>()   // boxes open at current token position
    var lastBaseline = 0.0
    var firstBaseline: Double? = null
    var marker = box.marker
    // inside marker: place marker inline for list-style-position: inside
    val rtl = s.direction == "rtl"
    val n = toks.size
    var markerTok = false

    if (marker != null && marker.inside) {
        // emulate inline marker as a leading atomic of marker width
        // handled by shifting first line start via indent
    }
    val insideMarkerW = if (marker != null && marker.inside) marker.let { layoutMarkerSize(it) } else 0.0
    val ellipsisLines = s.textOverflow == "ellipsis"

    while (i < n || (first && n == 0 && false)) {
        val lineStartIdx = i
        // available band at y
        val estH = strutLH
        var left = 0.0; var right = contentW
        fun band(yy: Double, hh: Double) {
            if (!bfc.isEmpty()) {
                left = max(0.0, bfc.leftEdge(bfcY + yy, max(hh, 0.01), bfcX) - bfcX)
                right = min(contentW, bfc.rightEdge(bfcY + yy, max(hh, 0.01), bfcX + contentW) - bfcX)
            } else { left = 0.0; right = contentW }
        }
        band(y, estH)
        var startX = left + (if (first) indent + insideMarkerW else 0.0)
        // leading skip: collapsible spaces at line start
        var j = i
        // reopen boxes from previous line
        val lineToks = ArrayList<Tok>()
        var x = startX
        var lastBreak = -1             // index into lineToks after which we may break
        var widthAtBreak = 0.0
        var hasContent = false
        var forced = false
        var pendingFloats = ArrayList<Tok>()
        val avail0 = right - startX
        // pass: gather tokens
        var overflowSplit: Tok? = null
        var curX = x
        while (j < n) {
            val t = toks[j]
            when (t.kind) {
                T_FLOAT -> {
                    // place float now, adjust band
                    layoutFloat(t.box!!, box, contentW, bfc, bfcX, bfcY, y, ownBfc)
                    band(y, estH)
                    j++; continue
                }
                T_ABS -> {
                    // static position: an originally inline-level box would sit where the inline content has got to; a block-level one (display:block, flex, grid...)
                    // starts at the line's left edge (CSS 2.1 10.3.7: the hypothetical box is a block, not an inline, box)
                    val d = t.box!!.style.display
                    val inlineLevel = d == "inline" || d == "inline-block" || d == "inline-flex" || d == "inline-grid" || d == "inline-table" || d == "ruby" || d == "ruby-text"
                    registerAbs(box, t.box!!, if (inlineLevel) curX else left, y); j++; continue
                }
                T_SPACE -> {
                    if (!hasContent && t.collapsible) { j++; continue }
                    lineToks.add(t); curX += t.w; j++
                    if (t.breakAfter) { lastBreak = lineToks.size - 1; widthAtBreak = curX }
                    continue
                }
                T_NEWLINE -> { lineToks.add(t); j++; forced = true; break }
                T_OPEN, T_CLOSE -> { lineToks.add(t); curX += t.w; j++; if (t.kind == T_OPEN) { } ; continue }
                else -> {
                    // WORD / ATOMIC / TAB
                    val w = t.w
                    val availRight = right
                    val fits = curX + w <= availRight + 0.01
                    val canBreakBefore = lineToks.isNotEmpty() && (lastBreak == lineToks.size - 1 || lastBreakCovers(lineToks, lastBreak))
                    if (!fits && hasContent && t.wrap) {
                        if (lastBreak >= 0) { break }
                    }
                    if (!fits && !hasContent && !bfc.isEmpty() && t.wrap) {
                        // try to find a wider band lower down
                        val nxt = bfc.nextEdge(bfcY + y)
                        if (nxt != null && lineToks.none { it.kind != T_OPEN && it.kind != T_CLOSE }) {
                            val newY = nxt - bfcY
                            y = newY; band(y, estH)
                            startX = left + (if (first) indent + insideMarkerW else 0.0); curX = startX
                            // re-evaluate same token
                            if (curX + w <= right + 0.01 || bfc.nextEdge(bfcY + y) == null) { /* fallthrough to place */ } else continue
                        }
                    }
                    if (!fits && t.kind == T_WORD && t.wrap && (s.overflowWrap == "break-word" || s.overflowWrap == "anywhere" || s.wordBreak == "break-word") && (curX + w > right + 0.01)) {
                        // split the word by characters to fit
                        val st = t.style; val font = fontOf(st)
                        val text = t.text!!
                        var k = 0; var wsum = 0.0
                        val room = right - curX
                        val boundary = if (hasContent && room < measurer.width(text.take(1), font)) 0 else null
                        if (boundary == 0) { break }
                        while (k < text.length) {
                            val cw = measurer.width(text.substring(k, k + Character.charCount(text.codePointAt(k))), font) + st.letterSpacing
                            if (wsum + cw > room && k > 0) break
                            wsum += cw; k += Character.charCount(text.codePointAt(k))
                        }
                        if (k in 1 until text.length) {
                            val head = Tok(T_WORD, wsum, t.box, text.substring(0, k), st, t.owner, true, true).also { it.textBox = t.textBox; it.chars = k }
                            val tail = Tok(T_WORD, measurer.width(text.substring(k), font) + st.letterSpacing * (text.length - k), t.box, text.substring(k), st, t.owner, t.breakAfter, true).also { it.textBox = t.textBox; it.chars = text.length - k }
                            // replace token in stream
                            (toks as ArrayList<Tok>)[j] = head
                            toks.add(j + 1, tail)
                            lineToks.add(head); curX += head.w; hasContent = true; j++
                            lastBreak = lineToks.size - 1
                            break
                        }
                    }
                    lineToks.add(t); curX += w; hasContent = true; j++
                    if (t.breakAfter || t.kind == T_ATOMIC) { lastBreak = lineToks.size - 1; widthAtBreak = curX }
                    if (!t.wrap) { /* no breaks */ }
                    continue
                }
            }
        }
        var endIdx = j
        if (!forced && j < n && lastBreak >= 0) {
            // we broke because of overflow: cut at lastBreak
            val keep = lastBreak + 1
            // tokens after lastBreak go to next line
            val consumedToks = lineToks.size
            val dropCount = consumedToks - keep
            if (dropCount > 0) {
                // move j back: need token indices; map lineToks back to toks by identity
                val lastKept = lineToks[keep - 1]
                var idx = j - 1; while (idx >= 0 && toks[idx] !== lastKept) idx--   // on this line: not a search of the whole paragraph per line
                endIdx = idx + 1
                while (lineToks.size > keep) lineToks.removeAt(lineToks.size - 1)
            }
        } else if (!forced && j < n && lastBreak < 0) {
            // no break opportunity; overflow line (we broke only if hasContent && lastBreak>=0, so this is an empty-line overflow)
        }
        // handle case where loop exited via break with empty line and nothing consumed (infinite loop guard)
        if (endIdx == lineStartIdx) {
            // force progress: take next non-float token
            var q = lineStartIdx
            while (q < n && (toks[q].kind == T_FLOAT || toks[q].kind == T_ABS)) q++
            if (q >= n) { i = n; if (lineToks.isEmpty()) break } else { if (toks[q] !in lineToks) lineToks.add(toks[q]); endIdx = q + 1 }
        }
        i = endIdx
        // skip following collapsible spaces at the start of the next line is handled by hasContent check
        // trim trailing collapsible spaces
        while (lineToks.isNotEmpty() && lineToks.last().kind == T_SPACE && lineToks.last().collapsible) lineToks.removeAt(lineToks.size - 1)
        // drop trailing close/open-only lines (no content)
        val hasVisible = lineToks.any { it.kind == T_WORD || it.kind == T_ATOMIC || it.kind == T_SPACE || it.kind == T_TAB }
        val hasNewline = lineToks.any { it.kind == T_NEWLINE }
        if (!hasVisible && !hasNewline) {
            // no content on this line: carry open/close state, no line box (unless inline boxes with padding... ignore)
            for (t in lineToks) { if (t.kind == T_OPEN) openStack.add(t.box as InlineBox) else if (t.kind == T_CLOSE) openStack.remove(t.box as InlineBox) }
            if (i >= n) break
            continue
        }
        // from the end: copying the rest of the paragraph per line made long paragraphs quadratic
        var lastVisible = toks.size - 1
        while (lastVisible >= i && toks[lastVisible].let { !(it.kind == T_WORD || it.kind == T_ATOMIC || it.kind == T_NEWLINE || it.kind == T_SPACE && !it.collapsible) }) lastVisible--
        val isLast = i >= n || lastVisible < i
        val line = finishLine(box, lineToks, openStack, y, left, right, startX, contentW, first, forced || isLast, strutAsc, strutDesc, strutHL, strutLH, rtl, insideMarkerW)
        lines.add(line); nLines++
        if (firstBaseline == null) firstBaseline = line.y + line.baseline
        lastBaseline = line.y + line.baseline
        // floats that did not fit alongside must be below: nothing else
        y = line.y + line.height
        first = false
        // update open stack
        for (t in lineToks) { if (t.kind == T_OPEN) openStack.add(t.box as InlineBox) else if (t.kind == T_CLOSE) openStack.remove(t.box as InlineBox) }
        if (i >= n) break
    }
    if (lines.isEmpty() && marker != null) {
        // empty list item still has a line for the marker
        val lh = strutLH
        lines.add(LineBox(0.0, lh, strutAsc + strutHL)); y = lh
        firstBaseline = strutAsc + strutHL; lastBaseline = firstBaseline
    }
    box.baselineOffset = firstBaseline?.let { it + box.contentY }
    box.lastBaselineOffset = if (lines.isEmpty()) null else lastBaseline + box.contentY
    return y
}

private fun lastBreakCovers(l: List<Tok>, lastBreak: Int): Boolean = false

private fun LayoutEngine.layoutMarkerSize(m: MarkerBox): Double {
    return if (m.imageUrl != null) (res.image(m.imageUrl)?.width ?: 0.0) + 8 else measurer.width(m.text ?: "", fontOf(m.style))
}

internal fun LayoutEngine.finishLine(
    box: BlockBox, toks: List<Tok>, openAtStart: List<InlineBox>, y: Double, left: Double, right: Double, startX: Double, contentW: Double,
    firstLine: Boolean, lastLine: Boolean, strutAsc: Double, strutDesc: Double, strutHL: Double, strutLH: Double, rtl: Boolean, insideMarkerW: Double,
): LineBox {
    val s = box.style
    // ---- compute vertical metrics
    // inline box stack with cumulative baseline shift
    class BoxState(val b: InlineBox, val shift: Double, val asc: Double, val desc: Double, val lh: Double, val align: String)
    val stack = ArrayList<BoxState>()
    fun pushBox(b: InlineBox) {
        val st = b.style; val f = fontOf(st)
        val a = measurer.ascent(f); val d = measurer.descent(f); val lh = st.lineHeightPx
        val parentShift = stack.lastOrNull()?.shift ?: 0.0
        var shift = parentShift
        val va = st.verticalAlignKw
        when (va) {
            "sub" -> shift += st.fontSize * 0.2
            "super" -> shift -= st.fontSize * 0.33
            "length" -> { val l = st.verticalAlign; shift -= if (l is Len.Abs && l.pct != 0.0) l.pct / 100 * lh else l.resolve(lh) }
            "middle" -> { val xh = measurer.xHeight(stack.lastOrNull()?.b?.style?.let { fontOf(it) } ?: fontOf(s)); shift = parentShift - xh / 2 + (a - d) / 2 }
            "text-top" -> { val pf = stack.lastOrNull()?.b?.style?.let { fontOf(it) } ?: fontOf(s); shift = parentShift - (measurer.ascent(pf) - a) }
            "text-bottom" -> { val pf = stack.lastOrNull()?.b?.style?.let { fontOf(it) } ?: fontOf(s); shift = parentShift + (measurer.descent(pf) - d) }
        }
        stack.add(BoxState(b, shift, a, d, lh, va))
    }
    for (b in openAtStart) pushBox(b)

    var top = -(strutAsc + strutHL); var bottom = strutDesc + strutHL
    class Ext(val t: Tok, val asc: Double, val desc: Double, val dy: Double, val align: String)
    val exts = ArrayList<Ext>()
    var alignedTop = ArrayList<Ext>(); var alignedBottom = ArrayList<Ext>()
    fun considerBox(bs: BoxState) {
        val hl = (bs.lh - (bs.asc + bs.desc)) / 2
        val t = bs.shift - (bs.asc + hl); val bt = bs.shift + bs.desc + hl
        if (bs.align == "top" || bs.align == "bottom") { /* handled when aligned */ }
        else { top = min(top, t); bottom = max(bottom, bt) }
    }
    for (bs in stack) considerBox(bs)
    // pass over tokens
    for (t in toks) {
        when (t.kind) {
            T_OPEN -> { pushBox(t.box as InlineBox); considerBox(stack.last()) }
            T_CLOSE -> { if (stack.isNotEmpty() && stack.last().b === t.box) stack.removeAt(stack.size - 1) }
            T_WORD, T_SPACE, T_TAB -> {
                val bs = stack.lastOrNull()
                val st = t.style; val f = fontOf(st)
                val a = measurer.ascent(f); val d = measurer.descent(f); val lh = st.lineHeightPx
                val hl = (lh - (a + d)) / 2
                val dy = bs?.shift ?: 0.0
                t.ascent = a; t.descent = d; t.dy = dy
                val ext = Ext(t, a + hl, d + hl, dy, bs?.align ?: "baseline")
                if (bs != null && (bs.align == "top" || bs.align == "bottom")) { if (bs.align == "top") alignedTop.add(ext) else alignedBottom.add(ext) }
                else { top = min(top, dy - (a + hl)); bottom = max(bottom, dy + d + hl) }
            }
            T_ATOMIC -> {
                val b = t.box!!
                val bs = stack.lastOrNull()
                val mH = b.h + b.mt + b.mb
                val base = atomicBaseline(b)
                val st = b.style
                var shift = bs?.shift ?: 0.0
                val va = st.verticalAlignKw
                val f = fontOf(s)
                when (va) {
                    "sub" -> shift += st.fontSize * 0.2
                    "super" -> shift -= st.fontSize * 0.33
                    "length" -> { val l = st.verticalAlign; shift -= if (l is Len.Abs && l.pct != 0.0) l.pct / 100 * st.lineHeightPx else l.resolve(st.lineHeightPx) }
                    "text-top" -> shift = (bs?.shift ?: 0.0) - measurer.ascent(f) + (base + b.mt)
                    "text-bottom" -> shift = (bs?.shift ?: 0.0) + measurer.descent(f) - (mH - base - b.mt)
                }
                var asc = base + b.mt; var desc = mH - asc
                if (va == "middle") { val mid = (bs?.shift ?: 0.0) - measurer.xHeight(f) / 2; shift = mid + (asc - desc) / 2 }
                t.dy = shift
                val ext = Ext(t, asc, desc, shift, va)
                if (va == "top") alignedTop.add(ext) else if (va == "bottom") alignedBottom.add(ext)
                else { top = min(top, shift - asc); bottom = max(bottom, shift + desc) }
            }
        }
    }
    // top/bottom aligned
    var lineH = bottom - top
    for (e in alignedTop + alignedBottom) lineH = max(lineH, e.asc + e.desc)
    // if aligned items extend the line, extend bottom
    if (lineH > bottom - top) bottom = top + lineH
    val baseline = -top
    val line = LineBox(y, bottom - top, baseline)

    // ---- horizontal placement
    var contentWidth = 0.0
    for (t in toks) contentWidth += t.w
    val availW = right - startX
    var offset = 0.0
    val align = s.textAlign.let { a -> when (a) { "start", "-webkit-auto" -> if (rtl) "right" else "left"; "end" -> if (rtl) "left" else "right"; "-webkit-left" -> "left"; "-webkit-right" -> "right"; "-webkit-center", "-internal-center" -> "center"; "match-parent" -> "left"; else -> a } }
    var justifyExtra = 0.0
    val free = availW - contentWidth
    when (align) {
        "center" -> offset = max(0.0, free / 2)
        "right" -> offset = max(0.0, free)
        "justify" -> if (!lastLine && free > 0) {
            val spaces = toks.count { it.kind == T_SPACE && it.wrap }
            if (spaces > 0) justifyExtra = free / spaces
        }
    }
    // For overflowing lines in rtl, align to the right edge
    if (rtl && free < 0 && align != "left") offset = free
    var x = startX + offset
    // rtl: lay tokens in visual order, reversed (basic)
    val ordered: List<Tok> = if (rtl) bidiOrder(toks) else toks
    class OpenInfo(val b: InlineBox, var startX: Double, var first: Boolean)
    val openInfos = ArrayList<OpenInfo>()
    val re = openAtStart.map { OpenInfo(it, x, false) }
    openInfos.addAll(re)
    var curFrag: TextFragment? = null
    var fragText = StringBuilder(); var fragStart = 0.0; var fragBox: TextBox? = null; var fragStyle: ComputedStyle? = null; var fragAscent = 0.0; var fragDy = 0.0; var fragTok: Tok? = null
    fun flushText() {
        val fb = fragBox ?: return
        val txt = fragText.toString()
        if (txt.isNotEmpty()) {
            val f = TextFragment(txt, fb, fragStyle!!, fragAscent)
            f.x = fragStart; f.w = x - fragStart
            val ext = exts.firstOrNull()
            f.y = y + baseline + fragDy - fragAscent
            f.h = fragStyle!!.fontSize * 1.2
            f.node = fb.node
            line.fragments.add(f)
        }
        fragText = StringBuilder(); fragBox = null
    }
    // y of fragments is relative to block content origin: y(line top) + baseline + dy - ascent
    val edgeInfos = ArrayList<Triple<InlineBox, Double, Boolean>>()  // closed edges to emit later
    val spanStarts = HashMap<InlineBox, Pair<Double, Boolean>>()
    for (b in openAtStart) spanStarts[b] = x to false
    val spanShift = HashMap<InlineBox, Double>()
    // recompute shifts for edge vertical placement
    run {
        val tmp = ArrayList<BoxState>()
        for (b in openAtStart) { val st = b.style; tmp.add(BoxState(b, 0.0, 0.0, 0.0, 0.0, "baseline")) }
    }
    val shiftStack = ArrayList<Pair<InlineBox, Double>>()
    for (b in openAtStart) shiftStack.add(b to shiftOfBox(b, shiftStack.lastOrNull()?.second ?: 0.0))
    for (t in ordered) {
        when (t.kind) {
            T_OPEN -> {
                flushText()
                val b = t.box as InlineBox
                val sh = shiftOfBox(b, shiftStack.lastOrNull()?.second ?: 0.0)
                shiftStack.add(b to sh)
                spanStarts[b] = x to t.first
                x += t.w
            }
            T_CLOSE -> {
                flushText()
                x += t.w
                val b = t.box as InlineBox
                val (sx, first) = spanStarts[b] ?: (startX to false)
                emitEdge(line, b, sx, x, first, t.last, y, baseline, shiftStack.lastOrNull { it.first === b }?.second ?: 0.0)
                spanStarts.remove(b)
                shiftStack.removeAll { it.first === b }
            }
            T_WORD, T_SPACE, T_TAB -> {
                if (fragBox !== t.textBox || fragStyle !== t.style || fragDy != t.dy) {
                    flushText(); fragBox = t.textBox; fragStyle = t.style; fragStart = x; fragAscent = t.ascent; fragDy = t.dy
                }
                if (t.kind == T_TAB) fragText.append(' ') else fragText.append(t.text)
                x += t.w + if (t.kind == T_SPACE && t.wrap) justifyExtra else 0.0
            }
            T_ATOMIC -> {
                flushText()
                val b = t.box!!
                val base = atomicBaseline(b)
                val f = AtomicFragment(b)
                val asc = base + b.mt
                f.x = x; f.w = b.w + b.ml + b.mr
                f.y = y + baseline + t.dy - asc
                f.h = b.h + b.mt + b.mb
                // position box relative to block container content origin
                b.x = x + b.ml
                b.y = f.y + b.mt
                if (t.dy != 0.0 || true) { }
                // vertical-align top/bottom
                when (b.style.verticalAlignKw) {
                    "top" -> b.y = y + b.mt
                    "bottom" -> b.y = y + line.height - b.h - b.mb
                }
                line.fragments.add(f)
                x += t.w
            }
            T_NEWLINE -> {}
        }
    }
    flushText()
    // close any boxes still open at line end (continue on next line)
    for ((b, sx) in spanStarts.entries.toList()) {
        val first = sx.second
        emitEdge(line, b, sx.first, x, first, false, y, baseline, shiftStack.lastOrNull { it.first === b }?.second ?: 0.0)
    }
    // vertical-align top/bottom for text tokens: shift their fragments
    if (alignedTop.isNotEmpty() || alignedBottom.isNotEmpty()) {
        for (e in alignedTop) shiftFragmentsFor(line, e.t, y + e.asc - 0.0 - (y + baseline + e.dy) + 0.0, y, baseline)
        for (e in alignedBottom) shiftFragmentsFor(line, e.t, (y + line.height - e.desc) - (y + baseline + e.dy), y, baseline)
    }
    line.x = startX + offset; line.width = contentWidth
    return line
}

private fun shiftFragmentsFor(line: LineBox, t: Tok, dyAdj: Double, y: Double, baseline: Double) {
    for (f in line.fragments) if (f is TextFragment && f.box === t.textBox) f.y += dyAdj
}

private fun LayoutEngine.shiftOfBox(b: InlineBox, parentShift: Double): Double {
    val st = b.style
    var shift = parentShift
    when (st.verticalAlignKw) {
        "sub" -> shift += st.fontSize * 0.2
        "super" -> shift -= st.fontSize * 0.33
        "length" -> { val l = st.verticalAlign; shift -= if (l is Len.Abs && l.pct != 0.0) l.pct / 100 * st.lineHeightPx else l.resolve(st.lineHeightPx) }
    }
    return shift
}

private fun LayoutEngine.emitEdge(line: LineBox, b: InlineBox, sx: Double, ex: Double, first: Boolean, last: Boolean, y: Double, baseline: Double, shift: Double) {
    val st = b.style
    if (st.isPositioned) {
        val f0 = fontOf(st); val asc = measurer.ascent(f0); val desc = measurer.descent(f0)
        val top = y + baseline + shift - asc - b.pt - b.bt; val bot = y + baseline + shift + desc + b.pb + b.bb
        val r = inlineRects[b]
        if (r == null || first) inlineRects[b] = doubleArrayOf(sx + (if (first) b.ml else 0.0), top, ex - (if (last) b.mr else 0.0), bot)
        else { r[2] = maxOf(r[2], ex); r[3] = maxOf(r[3], bot) }
    }
    val needs = st.backgroundColor != Color.TRANSPARENT || st.backgrounds.isNotEmpty() || st.borderTopWidth > 0 || st.borderBottomWidth > 0 || st.borderLeftWidth > 0 || st.borderRightWidth > 0 || st.boxShadow.isNotEmpty() || st.outlineWidth > 0
    if (!needs) return
    val f = fontOf(st); val a = measurer.ascent(f); val d = measurer.descent(f)
    val frag = InlineEdgeFragment(b, first, last)
    frag.x = sx; frag.w = max(0.0, ex - sx)
    frag.y = y + baseline + shift - a - b.pt - b.bt
    frag.h = a + d + b.pt + b.pb + b.bt + b.bb
    line.fragments.add(0, frag)
}

internal fun LayoutEngine.atomicBaseline(b: Box): Double {
    return when (b) {
        is BlockBox -> {
            if (b.style.clipsOverflow) b.h
            else (b.lastBaselineOffset ?: b.h)
        }
        is ReplacedBox -> if (b.kind == ReplacedKind.INPUT || b.kind == ReplacedKind.SELECT || b.kind == ReplacedKind.TEXTAREA) b.h * 0.5 + measurer.xHeight(fontOf(b.style)) * 0.5 + measurer.ascent(fontOf(b.style)) * 0 + (b.h - b.style.lineHeightPx) / 2 * 0 + if (b.kind == ReplacedKind.TEXTAREA) 0.0 else 0.0 else b.h
        else -> b.h
    }
}

/** Visual reordering of tokens on an RTL line (runs of LTR text/numbers keep internal order). */
internal fun bidiOrder(toks: List<Tok>): List<Tok> {
    if (toks.size < 2) return toks
    // group into runs: LTR runs are tokens whose text is primarily Latin/digits
    fun isLtr(t: Tok): Boolean {
        val tx = t.text ?: return false
        for (c in tx) { val d = Character.getDirectionality(c); if (d == Character.DIRECTIONALITY_LEFT_TO_RIGHT) return true; if (d == Character.DIRECTIONALITY_RIGHT_TO_LEFT || d == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC) return false }
        return false
    }
    val runs = ArrayList<MutableList<Tok>>()
    var curLtr: Boolean? = null
    for (t in toks) {
        if (t.kind == T_OPEN || t.kind == T_CLOSE) { runs.add(mutableListOf(t)); curLtr = null; continue }
        val ltr = if (t.kind == T_SPACE) (curLtr ?: false) else isLtr(t)
        if (curLtr == ltr && runs.isNotEmpty() && runs.last().first().kind !in SET_INLINELAYOUT_1) runs.last().add(t) else { runs.add(mutableListOf(t)); curLtr = ltr }
    }
    val out = ArrayList<Tok>()
    // reverse runs; keep LTR runs internal order, reverse RTL runs' tokens
    for (r in runs.reversed()) {
        val first = r.first()
        val ltr = first.kind != T_OPEN && first.kind != T_CLOSE && isLtr(first)
        if (ltr || first.kind == T_OPEN || first.kind == T_CLOSE) out.addAll(r) else out.addAll(r.reversed())
    }
    // swap open/close semantic for rtl: leave as-is
    return out
}

// sets the hot paths test against, built once
private val SET_INLINELAYOUT_1 = setOf(T_OPEN, T_CLOSE)
