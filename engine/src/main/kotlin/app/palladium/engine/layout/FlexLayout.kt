package app.palladium.engine.layout

import app.palladium.engine.css.*
import kotlin.math.*

private class FItem(val box: Box, val order: Int) {
    var base = 0.0          // flex base size (border-box, main axis)
    var hyp = 0.0           // hypothetical main size (border-box)
    var minMain = 0.0; var maxMain = Double.POSITIVE_INFINITY
    var grow = 0.0; var shrink = 1.0
    var target = 0.0
    var frozen = false
    var mainMargin0 = 0.0; var mainMargin1 = 0.0   // start/end margins (auto => 0, tracked separately)
    var crossMargin0 = 0.0; var crossMargin1 = 0.0
    var autoMain0 = false; var autoMain1 = false; var autoCross0 = false; var autoCross1 = false
    var cross = 0.0         // border-box cross size
    var mainPos = 0.0; var crossPos = 0.0
    val outerBase get() = base + mainMargin0 + mainMargin1
    val outerHyp get() = hyp + mainMargin0 + mainMargin1
}

private class FLine(val items: ArrayList<FItem> = ArrayList()) { var cross = 0.0; var crossPos = 0.0; var maxAscent = 0.0 }

internal fun LayoutEngine.flexIntrinsic(box: BlockBox, min: Boolean): Double {
    val row = box.style.flexDirection.startsWith("row")
    val items = box.children.filter { !it.isOutOfFlow }
    if (items.isEmpty()) return 0.0
    val gap = box.style.columnGap.resolve(0.0)
    return if (row) {
        val ws = items.map { if (min) outerMin(it) else outerMax(it) }
        val wrap = box.style.flexWrap != "nowrap"
        if (min && wrap) ws.maxOrNull() ?: 0.0 else ws.sum() + gap * (items.size - 1)
    } else items.maxOf { if (min) outerMin(it) else outerMax(it) }
}

internal fun LayoutEngine.layoutFlex(box: BlockBox, contentW: Double, explicitH: Double?, minH: Double, maxH: Double?): Double {
    val s = box.style
    val rtl = s.direction == "rtl"
    val dir = s.flexDirection
    val horizontal = dir.startsWith("row")
    var reverse = dir.endsWith("reverse")
    if (horizontal && rtl) reverse = !reverse
    val wrap = s.flexWrap != "nowrap"
    val wrapReverse = s.flexWrap == "wrap-reverse"
    fun clampHeight(h: Double) = max(0.0, max(minH, min(h, maxH ?: Double.POSITIVE_INFINITY)))
    val fixedContentH = explicitH?.let { clampHeight(it) }
    val mainGap = if (horizontal) s.columnGap.resolve(contentW) else s.rowGap.resolve(fixedContentH ?: 0.0)
    val crossGap = if (horizontal) s.rowGap.resolve(fixedContentH ?: 0.0) else s.columnGap.resolve(contentW)
    val containerMain: Double? = if (horizontal) contentW else fixedContentH
    val containerCross: Double? = if (horizontal) fixedContentH else contentW

    // ---- collect items
    val items = ArrayList<FItem>()
    var idx = 0
    for (c in box.children) {
        if (c.isOutOfFlow) { registerAbs(box, c, 0.0, 0.0); continue }
        if (c is BlockBox && c.kind == Kind.TABLE_COLUMN) continue
        resolveBox(c, contentW)
        items.add(FItem(c, c.style.order))
        idx++
    }
    items.sortWith(compareBy { it.order })
    if (items.isEmpty()) return fixedContentH ?: 0.0

    // ---- sizes
    fun mainOf(b: Box) = if (horizontal) b.w else b.h
    for (it in items) {
        val b = it.box; val st = b.style
        it.grow = st.flexGrow; it.shrink = st.flexShrink
        if (horizontal) { it.mainMargin0 = b.ml; it.mainMargin1 = b.mr; it.autoMain0 = b.autoML; it.autoMain1 = b.autoMR; it.crossMargin0 = b.mt; it.crossMargin1 = b.mb; it.autoCross0 = b.autoMT; it.autoCross1 = b.autoMB }
        else { it.mainMargin0 = b.mt; it.mainMargin1 = b.mb; it.autoMain0 = b.autoMT; it.autoMain1 = b.autoMB; it.crossMargin0 = b.ml; it.crossMargin1 = b.mr; it.autoCross0 = b.autoML; it.autoCross1 = b.autoMR }
        val padBorderMain = if (horizontal) b.pl + b.pr + b.bl + b.br else b.pt + b.pb + b.bt + b.bb
        val padBorderCross = if (horizontal) b.pt + b.pb + b.bt + b.bb else b.pl + b.pr + b.bl + b.br
        val mainSpec = if (horizontal) st.width else st.height
        val basisSpec = st.flexBasis
        val bb = st.borderBoxSizing
        fun toBorder(v: Double) = if (bb) max(v, padBorderMain) else v + padBorderMain
        val pctBase = containerMain ?: 0.0
        val definiteBase = containerMain != null
        fun lenToBorder(l: Len): Double? = if (l is Len.Auto || l is Len.Keyword || (l.hasPct && !definiteBase)) null else toBorder(l.resolve(pctBase))
        var base: Double? = null
        if (basisSpec !is Len.Auto) {
            if (basisSpec is Len.Keyword) base = if (basisSpec.name == "min-content") outerMinMain(b, horizontal) else null
            else base = lenToBorder(basisSpec)
        }
        if (base == null) base = lenToBorder(mainSpec)
        if (base == null && b is ReplacedBox) { sizeReplaced(b, contentW); base = mainOf(b) }
        if (base == null) {
            // content size
            if (horizontal) {
                val kw = (mainSpec as? Len.Keyword)?.name
                base = if (kw == "min-content") minContent(b) + padBorderMain else maxContent(b) + padBorderMain
            } else {
                // column: height from content when laid out at final cross width
                val w = flexItemCrossForMeasure(b, containerCross ?: contentW, contentW)
                layoutFlexItem(b, w, null, contentW)
                base = b.h
            }
        }
        it.base = max(base, padBorderMain)
        // min/max
        val minSpec = if (horizontal) st.minWidth else st.minHeight
        val maxSpec = if (horizontal) st.maxWidth else st.maxHeight
        var mx = Double.POSITIVE_INFINITY
        if (maxSpec != null && maxSpec !is Len.Keyword && !(maxSpec.hasPct && !definiteBase)) mx = toBorder(maxSpec.resolve(pctBase))
        var mn: Double
        if (minSpec is Len.Auto || minSpec is Len.Keyword) {
            val clipped = if (horizontal) st.overflowX != "visible" else st.overflowY != "visible"
            if (clipped) mn = 0.0
            else {
                val contentMin = if (horizontal) (if (b is ReplacedBox) mainOf(b) else minContent(b) + padBorderMain) else (if (b is BlockBox && !(mainSpec is Len.Auto)) it.base else if (b is BlockBox) { layoutFlexItem(b, flexItemCrossForMeasure(b, containerCross ?: contentW, contentW), null, contentW); b.h } else b.h)
                val specified = lenToBorder(mainSpec)
                mn = if (specified != null) min(specified, contentMin) else contentMin
                if (mx < mn) mn = mx
            }
        } else mn = if (minSpec.hasPct && !definiteBase) 0.0 else toBorder(minSpec.resolve(pctBase))
        it.minMain = max(mn, padBorderMain)
        mx = max(mx, it.minMain)
        it.maxMain = mx
        it.hyp = min(max(it.base, it.minMain), it.maxMain)
    }

    // ---- lines
    val lines = ArrayList<FLine>()
    if (!wrap || containerMain == null) lines.add(FLine().also { it.items.addAll(items) })
    else {
        var cur = FLine(); var used = 0.0
        for (it in items) {
            val sz = it.outerHyp
            if (cur.items.isNotEmpty() && used + sz + mainGap > containerMain + 0.01) { lines.add(cur); cur = FLine(); used = 0.0 }
            if (cur.items.isNotEmpty()) used += mainGap
            cur.items.add(it); used += sz
        }
        if (cur.items.isNotEmpty()) lines.add(cur)
    }

    // ---- resolve flexible lengths
    val mainSize = containerMain ?: run {
        // auto main (column with auto height): content size = max line sum of hypothetical sizes
        lines.maxOf { l -> l.items.sumOf { it.outerHyp } + mainGap * (l.items.size - 1) }
    }
    for (line in lines) {
        val its = line.items
        val gaps = mainGap * (its.size - 1)
        val sumHyp = its.sumOf { it.outerHyp } + gaps
        val growing = sumHyp < mainSize
        for (it in its) {
            it.frozen = false
            val flexFactor = if (growing) it.grow else it.shrink
            if (flexFactor == 0.0 || (growing && it.base > it.hyp) || (!growing && it.base < it.hyp)) { it.target = it.hyp; it.frozen = true }
            else it.target = it.base
        }
        var guard = 0
        while (its.any { !it.frozen } && guard++ < 100) {
            val used = its.sumOf { if (it.frozen) it.target + it.mainMargin0 + it.mainMargin1 else it.base + it.mainMargin0 + it.mainMargin1 } + gaps
            var free = mainSize - used
            val unfrozen = its.filter { !it.frozen }
            val sumFactor = unfrozen.sumOf { if (growing) it.grow else it.shrink * it.base }
            val sumGrowRaw = unfrozen.sumOf { it.grow }
            if (growing) {
                if (sumGrowRaw < 1.0) { val scaled = free * sumGrowRaw; if (abs(scaled) < abs(free)) free = scaled }
            }
            if (sumFactor > 0) {
                for (it in unfrozen) {
                    val ratio = (if (growing) it.grow else it.shrink * it.base) / sumFactor
                    it.target = it.base + free * ratio
                }
            } else for (it in unfrozen) it.target = it.base
            var totalViolation = 0.0
            val violations = HashMap<FItem, Double>()
            for (it in unfrozen) {
                val clamped = min(max(it.target, it.minMain), it.maxMain)
                violations[it] = clamped - it.target
                totalViolation += clamped - it.target
                it.target = clamped
            }
            for (it in unfrozen) {
                val v = violations[it] ?: 0.0
                if (totalViolation == 0.0 || (totalViolation > 0 && v > 0) || (totalViolation < 0 && v < 0)) it.frozen = true
            }
        }
    }

    // ---- cross sizes
    for (line in lines) {
        for (it in line.items) {
            val b = it.box
            if (horizontal) {
                // layout at target width to get natural height
                layoutFlexItem(b, it.target, fixedHeightOf(b, containerCross, contentW), contentW)
                it.cross = b.h
            } else {
                val w = flexItemCrossForMeasure(b, containerCross ?: contentW, contentW)
                layoutFlexItem(b, w, it.target, contentW)
                it.cross = b.w
            }
        }
        line.cross = line.items.maxOf { it.cross + it.crossMargin0 + it.crossMargin1 }
    }
    // multi-line: align-content
    val totalCrossGaps = crossGap * (lines.size - 1)
    val linesCross = lines.sumOf { it.cross } + totalCrossGaps
    val crossSize = containerCross ?: clampHeight(linesCross)
    // Single-line containers align items against the used cross size, including min/max-height.
    if (!wrap) lines[0].cross = crossSize
    if (wrap && lines.size >= 1) {
        val free = crossSize - linesCross
        val ac = if (s.alignContent == "normal") "stretch" else s.alignContent
        var start = 0.0; var between = 0.0
        when (ac) {
            "flex-start", "start" -> {}
            "flex-end", "end" -> start = free
            "center" -> start = free / 2
            "space-between" -> if (lines.size > 1) between = free / (lines.size - 1)
            "space-around" -> { between = free / lines.size; start = between / 2 }
            "space-evenly" -> { between = free / (lines.size + 1); start = between }
            else -> if (free > 0) for (l in lines) l.cross += free / lines.size
        }
        var pos = start
        val ordered = if (wrapReverse) lines.reversed() else lines
        for (l in ordered) { l.crossPos = pos; pos += l.cross + crossGap + between }
    } else lines[0].crossPos = 0.0
    if (!wrap) lines[0].crossPos = 0.0

    // ---- align items & final layout
    for (line in lines) {
        // baseline group
        var maxAsc = 0.0
        for (it in line.items) {
            val al = alignOf(it.box, s)
            if (al == "baseline" || al == "first baseline") { val b = it.box; val asc = (if (horizontal) (b as? BlockBox)?.baselineOffset ?: b.h else b.h) + it.crossMargin0; maxAsc = max(maxAsc, asc) }
        }
        line.maxAscent = maxAsc
        // main axis positions
        val its = line.items
        val used = its.sumOf { it.target + it.mainMargin0 + it.mainMargin1 } + mainGap * (its.size - 1)
        var free = mainSize - used
        val autoCount = its.sumOf { (if (it.autoMain0) 1 else 0) + (if (it.autoMain1) 1 else 0) }
        var startOff = 0.0; var between = 0.0
        if (autoCount > 0 && free > 0) {
            val each = free / autoCount
            for (it in its) { if (it.autoMain0) it.mainMargin0 = each; if (it.autoMain1) it.mainMargin1 = each }
            free = 0.0
        } else {
            val jc = if (s.justifyContent == "normal") "flex-start" else s.justifyContent
            val eff = when (jc) {
                "start" -> if (reverse) "flex-end" else "flex-start"
                "end" -> if (reverse) "flex-start" else "flex-end"
                "left" -> if (!horizontal || !reverse) "flex-start" else "flex-end"
                "right" -> if (!horizontal || !reverse) "flex-end" else "flex-start"
                else -> jc
            }
            val effF = eff
            when (effF) {
                "flex-start" -> {}
                "flex-end" -> startOff = free
                "center" -> startOff = free / 2
                "space-between" -> if (its.size > 1 && free > 0) between = free / (its.size - 1)
                "space-around" -> if (free > 0) { between = free / its.size; startOff = between / 2 } else startOff = free / 2
                "space-evenly" -> if (free > 0) { between = free / (its.size + 1); startOff = between } else startOff = free / 2
                "stretch" -> {}
            }
        }
        val seq = its
        var pos = if (reverse) mainSize - startOff else startOff
        // for reverse we place from the end backward
        for (it in seq) {
            val outer = it.target + it.mainMargin0 + it.mainMargin1
            if (reverse) { pos -= outer; it.mainPos = pos + it.mainMargin0; pos -= mainGap + between }
            else { it.mainPos = pos + it.mainMargin0; pos += outer + mainGap + between }
        }
        // cross
        for (it in its) {
            val b = it.box
            var al = alignOf(b, s)
            if (wrapReverse && (al == "flex-start" || al == "start")) al = "flex-end" else if (wrapReverse && (al == "flex-end" || al == "end")) al = "flex-start"
            val crossAutoMargins = (if (it.autoCross0) 1 else 0) + (if (it.autoCross1) 1 else 0)
            val outerCross = it.cross + it.crossMargin0 + it.crossMargin1
            val crossSpec = if (horizontal) b.style.height else b.style.width
            var cs = it.cross
            if (al == "stretch" && crossSpec is Len.Auto && crossAutoMargins == 0) {
                cs = line.cross - it.crossMargin0 - it.crossMargin1
                if (!horizontal) cs = clampItemWidth(b, cs, contentW)   // a stretched item still obeys its max-width
                if (abs(cs - it.cross) > 0.01 && cs > 0) {
                    if (horizontal) layoutFlexItem(b, it.target, cs, contentW) else layoutFlexItem(b, cs, it.target, contentW)
                    it.cross = if (horizontal) b.h else b.w
                    cs = it.cross
                }
            }
            val free2 = line.cross - (cs + it.crossMargin0 + it.crossMargin1)
            var off = 0.0
            if (crossAutoMargins > 0 && free2 > 0) {
                val each = free2 / crossAutoMargins
                if (it.autoCross0) it.crossMargin0 = each; if (it.autoCross1) it.crossMargin1 = each
                off = it.crossMargin0
            } else off = it.crossMargin0 + when (al) {
                "flex-end", "end", "self-end" -> free2
                "center" -> free2 / 2
                "baseline", "first baseline", "last baseline" -> max(0.0, line.maxAscent - ((b as? BlockBox)?.baselineOffset ?: b.h) - it.crossMargin0).let { if (horizontal) it else 0.0 }
                else -> 0.0
            }
            it.crossPos = line.crossPos + off
        }
    }
    // ---- position boxes
    for (line in lines) for (it in line.items) {
        val b = it.box
        if (horizontal) { b.x = it.mainPos; b.y = it.crossPos; if (b is BlockBox || b is ReplacedBox) { b.ml = it.mainMargin0; b.mr = it.mainMargin1; b.mt = it.crossMargin0; b.mb = it.crossMargin1 } }
        else { b.y = it.mainPos; b.x = it.crossPos; b.mt = it.mainMargin0; b.mb = it.mainMargin1; b.ml = it.crossMargin0; b.mr = it.crossMargin1 }
    }
    // baseline of the container: first item's
    val firstItem = lines.firstOrNull()?.items?.firstOrNull()
    (firstItem?.box as? BlockBox)?.baselineOffset?.let { box.baselineOffset = it + firstItem.box.y + box.contentY }
    box.lastBaselineOffset = box.baselineOffset
    val resultMain = mainSize
    return if (horizontal) crossSize else (fixedContentH ?: resultMain)
}

private fun LayoutEngine.outerMinMain(b: Box, horizontal: Boolean): Double = if (horizontal) minContent(b) + b.pl + b.pr + b.bl + b.br else b.h

private fun alignOf(b: Box, container: ComputedStyle): String {
    val self = b.style.alignSelf
    val v = if (self == "auto" || self == "normal") container.alignItems else self
    return when (v) { "normal" -> "stretch"; "start", "self-start" -> "flex-start"; "end", "self-end" -> "flex-end"; "left" -> "flex-start"; "right" -> "flex-end"; else -> v }
}

/** [w] (a border-box width of a column flex item) limited by the item's own `min-width` and `max-width` (percentages of [base]). */
private fun clampItemWidth(b: Box, w: Double, base: Double): Double {
    val st = b.style
    val pb = b.pl + b.pr + b.bl + b.br
    fun toBorder(v: Double) = if (st.borderBoxSizing) v else v + pb
    var r = w
    st.maxWidth?.let { if (it !is Len.Keyword && !(it.hasPct && base <= 0.0)) r = min(r, toBorder(it.resolve(base))) }
    st.minWidth.let { if (it !is Len.Auto && it !is Len.Keyword && !(it.hasPct && base <= 0.0)) r = max(r, toBorder(it.resolve(base))) }
    return r
}

/** Cross (width) used to measure a column item's height (with the item's min-width and max-width applied). */
private fun LayoutEngine.flexItemCrossForMeasure(b: Box, containerCross: Double, contentW: Double): Double {
    val st = b.style
    val spec = st.width
    val pb = b.pl + b.pr + b.bl + b.br
    val avail = containerCross - b.ml - b.mr
    if (spec !is Len.Auto && spec !is Len.Keyword) return clampItemWidth(b, spec.resolve(containerCross).let { if (st.borderBoxSizing) it else it + pb }, containerCross)
    val al = alignOf(b, ComputedStyle())
    return clampItemWidth(b, if (b.parent.let { (it as? BlockBox)?.style?.alignItems } .let { it == null || it == "normal" || it == "stretch" } && st.alignSelf.let { it == "auto" || it == "stretch" || it == "normal" }) max(avail, pb.toDouble())
    else min(max(minContent(b) + pb, avail), maxContent(b) + pb), containerCross)
}

private fun LayoutEngine.fixedHeightOf(b: Box, containerCross: Double?, contentW: Double): Double? = null

/** Layout flex item with border-box width [w] (null => natural) and border-box height [h] (null => natural). */
private fun LayoutEngine.layoutFlexItem(b: Box, w: Double?, h: Double?, cbW: Double) {
    when (b) {
        is BlockBox -> layoutBlock(b, cbW, FloatCtx(), 0.0, 0.0, forceBfc = true, fixedW = w, fixedH = h)
        is ReplacedBox -> {
            sizeReplaced(b, cbW)
            if (w != null) { val k = if (b.w > 0) w / b.w else 1.0; if (b.style.height is Len.Auto && h == null) b.h = b.h * k; b.w = w }
            if (h != null) b.h = h
        }
        else -> {}
    }
}
