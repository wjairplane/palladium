package app.palladium.engine.layout

import app.palladium.engine.css.*
import kotlin.math.*

private class Cell(val box: BlockBox, val row: Int, val col: Int, val cs: Int, val rs: Int) {
    var minW = 0.0; var maxW = 0.0; var specW: Double? = null; var pctW: Double? = null
}

private class TGrid {
    val rowBoxes = ArrayList<BlockBox>()
    val groups = ArrayList<Pair<BlockBox, IntRange>>()
    val cells = ArrayList<Cell>()
    var cols = 0
    val colBoxes = ArrayList<BlockBox?>()
    val captions = ArrayList<BlockBox>()
}

private fun buildGrid(table: BlockBox): TGrid {
    val g = TGrid()
    val headers = ArrayList<BlockBox>(); val bodies = ArrayList<BlockBox>(); val footers = ArrayList<BlockBox>()
    val loose = ArrayList<BlockBox>()
    val order = ArrayList<Pair<BlockBox?, List<BlockBox>>>() // (group, rows)
    val groupsOrdered = ArrayList<BlockBox>()
    for (c in table.children) {
        if (c !is BlockBox) continue
        when (c.kind) {
            Kind.TABLE_CAPTION -> g.captions.add(c)
            Kind.TABLE_COLUMN -> {
                var any = false
                for (cc in c.children) if (cc is BlockBox && cc.kind == Kind.TABLE_COLUMN) { repeat((cc.element?.getAttribute("span")?.toIntOrNull() ?: 1).coerceIn(1, 1000)) { g.colBoxes.add(cc) }; any = true }
                if (!any) repeat((c.element?.getAttribute("span")?.toIntOrNull() ?: 1).coerceIn(1, 1000)) { g.colBoxes.add(c) }
            }
            Kind.TABLE_ROW_GROUP -> {
                when (c.style.display) { "table-header-group" -> headers.add(c); "table-footer-group" -> footers.add(c); else -> bodies.add(c) }
            }
            Kind.TABLE_ROW -> { bodies.add(c) }
            else -> {}
        }
    }
    val sequence = ArrayList<BlockBox>(); sequence.addAll(headers.take(1)); sequence.addAll(bodies); sequence.addAll(headers.drop(1)); sequence.addAll(footers)
    val occupied = HashMap<Long, Boolean>()
    fun occ(r: Int, c: Int) = occupied[r.toLong() * 100000 + c] == true
    var rowIdx = 0
    fun addRow(row: BlockBox) {
        g.rowBoxes.add(row)
        var col = 0
        for (cell in row.children) {
            if (cell !is BlockBox || cell.kind != Kind.TABLE_CELL) continue
            while (occ(rowIdx, col)) col++
            val cs = cell.colspan.coerceAtLeast(1); val rs = cell.rowspan.coerceAtLeast(1)
            g.cells.add(Cell(cell, rowIdx, col, cs, rs))
            for (rr in 0 until rs) for (cc in 0 until cs) occupied[(rowIdx + rr).toLong() * 100000 + col + cc] = true
            col += cs
            g.cols = max(g.cols, col)
        }
        rowIdx++
    }
    for (item in sequence) {
        if (item.kind == Kind.TABLE_ROW) addRow(item)
        else { val start = rowIdx; for (r in item.children) if (r is BlockBox && r.kind == Kind.TABLE_ROW) addRow(r); g.groups.add(item to (start until rowIdx)) }
    }
    // clamp rowspans
    return g
}

private fun LayoutEngine.cellExtra(c: BlockBox) = c.pl + c.pr + c.bl + c.br

internal fun LayoutEngine.tableIntrinsic(box: BlockBox, min: Boolean): Double {
    val g = buildGrid(box)
    if (g.cols == 0) return 0.0
    resolveBox(box, 0.0)
    val (mins, maxs) = columnMinMax(box, g, 0.0)
    val sp = if (box.style.borderCollapse == "collapse") 0.0 else box.style.borderSpacingH
    val total = (if (min) mins.sum() else maxs.sum()) + sp * (g.cols + 1)
    var caption = 0.0
    for (c in g.captions) caption = max(caption, if (min) minContent(c) + cellExtra(c) else maxContent(c) + cellExtra(c))
    val specified = box.style.width.let { if (it is Len.Abs && it.pct == 0.0) it.px - (box.pl + box.pr + box.bl + box.br).let { e -> if (box.style.borderBoxSizing) e else 0.0 } else null }
    return max(max(total, caption), specified ?: 0.0)
}

private fun LayoutEngine.columnMinMax(table: BlockBox, g: TGrid, cbW: Double): Pair<DoubleArray, DoubleArray> {
    val n = g.cols
    val mins = DoubleArray(n); val maxs = DoubleArray(n)
    for (cell in g.cells) {
        val b = cell.box
        resolveBox(b, cbW)
        val extra = cellExtra(b)
        cell.minW = minContent(b) + extra
        cell.maxW = max(maxContent(b) + extra, cell.minW)
        val sw = b.style.width
        if (sw is Len.Abs && sw.pct == 0.0) { val w = sw.px + (if (b.style.borderBoxSizing) 0.0 else extra); cell.specW = w; cell.maxW = max(w, cell.minW); if (cell.cs == 1) cell.minW = max(cell.minW, min(w, cell.minW)) }
        else if (sw is Len.Abs && sw.pct != 0.0) cell.pctW = sw.pct
        if (b.style.whiteSpace == "nowrap" || b.element?.hasAttribute("nowrap") == true) cell.minW = cell.maxW
    }
    for (cell in g.cells) if (cell.cs == 1) { mins[cell.col] = max(mins[cell.col], cell.minW); maxs[cell.col] = max(maxs[cell.col], cell.maxW) }
    for (cell in g.cells.sortedBy { it.cs }) if (cell.cs > 1) {
        val range = cell.col until min(n, cell.col + cell.cs)
        val curMin = range.sumOf { mins[it] }; val curMax = range.sumOf { maxs[it] }
        if (cell.minW > curMin) { val d = (cell.minW - curMin) / range.count(); for (i in range) mins[i] += d }
        if (cell.maxW > curMax) {
            val d = cell.maxW - curMax
            val tot = range.sumOf { maxs[it] }
            for (i in range) maxs[i] += if (tot > 0) d * maxs[i] / tot else d / range.count()
        }
    }
    for (i in 0 until n) maxs[i] = max(maxs[i], mins[i])
    // <col> widths
    for (i in 0 until min(n, g.colBoxes.size)) {
        val cb = g.colBoxes[i] ?: continue
        val w = cb.style.width
        if (w is Len.Abs && w.pct == 0.0 && w.px > 0) { mins[i] = max(mins[i], min(w.px, maxs[i])); maxs[i] = max(maxs[i], w.px); mins[i] = max(mins[i], 0.0) }
    }
    return mins to maxs
}

internal fun LayoutEngine.layoutTableBox(box: BlockBox, cbW: Double, bfc: FloatCtx, pBfcX: Double, pBfcY: Double, fixedW: Double?) {
    val s = box.style
    resolveBox(box, cbW)
    val g = buildGrid(box)
    val collapsed = s.borderCollapse == "collapse"
    val n = g.cols
    val nRows = g.rowBoxes.size
    val info = TableInfo(); box.tableInfo = info
    info.columns = n; info.rows = nRows; info.collapsed = collapsed
    val spH = if (collapsed) 0.0 else s.borderSpacingH
    val spV = if (collapsed) 0.0 else s.borderSpacingV
    info.spacingH = spH; info.spacingV = spV

    // ---- collapsed borders: resolve edge widths
    if (collapsed) collapseBorders(box, g)
    val extraH = box.pl + box.pr + box.bl + box.br
    val extraV = box.pt + box.pb + box.bt + box.bb

    // ---- outer width
    val wSpec = s.width
    var tableW: Double? = null
    if (fixedW != null) tableW = fixedW
    else if (wSpec is Len.Abs || wSpec is Len.Fn) tableW = wSpec.resolve(cbW).let { if (s.borderBoxSizing) it else it + extraH }
    val availOuter = cbW - box.ml - box.mr

    if (n == 0) {
        box.w = max(tableW ?: 0.0, extraH); box.x = box.ml; box.h = extraV; return
    }
    val fixedLayout = s.tableLayout == "fixed" && tableW != null
    val (mins, maxs) = if (fixedLayout) fixedColumns(g, tableW!! - extraH - spH * (n + 1)) else columnMinMax(box, g, cbW)
    val spacingTotal = spH * (n + 1)
    var colW = DoubleArray(n)
    val sumMin = mins.sum(); val sumMax = maxs.sum()
    val contentTarget: Double
    if (tableW != null) {
        contentTarget = max(tableW - extraH - spacingTotal, sumMin)
    } else {
        val avail = availOuter - extraH - spacingTotal
        contentTarget = if (sumMax <= avail) sumMax else max(sumMin, avail)
    }
    // percentage columns
    val pct = DoubleArray(n)
    for (c in g.cells) c.pctW?.let { if (c.cs == 1) pct[c.col] = max(pct[c.col], it) }
    for (i in 0 until min(n, g.colBoxes.size)) g.colBoxes[i]?.style?.width?.let { if (it is Len.Abs && it.pct != 0.0) pct[i] = max(pct[i], it.pct) }
    if (fixedLayout) {
        for (i in 0 until n) colW[i] = maxs[i]
        val tot = colW.sum(); if (tot < contentTarget) { val unspec = (0 until n).filter { maxs[it] == 0.0 }; if (unspec.isNotEmpty()) for (i in unspec) colW[i] = (contentTarget - tot) / unspec.size else for (i in 0 until n) colW[i] += (contentTarget - tot) / n }
    } else {
        val sumPct = pct.sum()
        val remaining = DoubleArray(n)
        var fixedByPct = 0.0
        for (i in 0 until n) if (pct[i] > 0) { colW[i] = max(mins[i], contentTarget * min(pct[i], 100.0) / 100.0); fixedByPct += colW[i] }
        val restIdx = (0 until n).filter { pct[it] == 0.0 }
        val restTarget = max(0.0, contentTarget - fixedByPct)
        val restMin = restIdx.sumOf { mins[it] }; val restMax = restIdx.sumOf { maxs[it] }
        if (restIdx.isNotEmpty()) {
            if (restTarget >= restMax) {
                val extra = restTarget - restMax
                // distribute extra proportional to max widths (or evenly if all zero)
                for (i in restIdx) colW[i] = maxs[i] + if (restMax > 0) extra * maxs[i] / restMax else extra / restIdx.size
            } else if (restTarget <= restMin) { for (i in restIdx) colW[i] = mins[i] }
            else {
                val t = (restTarget - restMin) / (restMax - restMin)
                for (i in restIdx) colW[i] = mins[i] + (maxs[i] - mins[i]) * t
            }
        } else if (fixedByPct < contentTarget && tableW != null) { val d = (contentTarget - fixedByPct) / n; for (i in 0 until n) colW[i] += d }
    }
    val gridW = colW.sum() + spacingTotal
    val captionMin = g.captions.maxOfOrNull { minContent(it) + cellExtra(it) + it.ml + it.mr } ?: 0.0
    box.w = if (tableW != null) max(tableW, gridW + extraH) else max(gridW, min(captionMin, availOuter - extraH)) + extraH
    box.x = box.ml
    // auto margins for centering
    if (tableW != null || true) {
        val rem = cbW - box.w - box.ml - box.mr
        if (rem > 0 && fixedW == null) { if (box.autoML && box.autoMR) { box.ml = rem / 2; box.mr = rem / 2; box.x = box.ml } else if (box.autoML) { box.ml = rem; box.x = box.ml } }
    }
    info.colWidths = colW
    // column x positions (relative to table content origin)
    val colX = DoubleArray(n)
    var x = spH
    val contentW = box.w - extraH
    for (i in 0 until n) { colX[i] = x; x += colW[i] + spH }
    info.colX = colX

    // ---- push as containing block for abspos (tables can be positioned)
    // ---- caption(s) top
    var y = 0.0
    val topCaps = g.captions.filter { it.style.captionSide != "bottom" }
    val bottomCaps = g.captions.filter { it.style.captionSide == "bottom" }
    for (cap in topCaps) { layoutBlock(cap, contentW, FloatCtx(), 0.0, 0.0, forceBfc = true, fixedW = contentW - cap.ml - cap.mr); cap.x = cap.ml; cap.y = y + cap.mt; y += cap.h + cap.mt + cap.mb }

    // ---- lay out cells to get row heights
    val rowH = DoubleArray(nRows)
    val rowBaseline = DoubleArray(nRows)
    for (c in g.cells) {
        val b = c.box
        val spanW = (c.col until min(n, c.col + c.cs)).sumOf { colW[it] } + spH * (min(n, c.col + c.cs) - c.col - 1)
        b.padExtraTop = 0.0
        layoutBlock(b, spanW, FloatCtx(), 0.0, 0.0, forceBfc = true, fixedW = spanW)
        if (c.rs == 1) {
            val hh = cellDeclaredHeight(b)
            rowH[c.row] = max(rowH[c.row], max(b.h, hh))
        }
        if (b.style.verticalAlignKw == "baseline" || b.style.verticalAlignKw == "length" && false) {
            if (c.rs == 1) rowBaseline[c.row] = max(rowBaseline[c.row], b.baselineOffset ?: b.h)
        }
    }
    // row declared heights
    for ((i, r) in g.rowBoxes.withIndex()) { val h = r.style.height; if (h is Len.Abs && h.pct == 0.0) rowH[i] = max(rowH[i], h.px) }
    // rowspan cells
    for (c in g.cells.filter { it.rs > 1 }) {
        val last = min(nRows, c.row + c.rs)
        val cur = (c.row until last).sumOf { rowH[it] } + spV * (last - c.row - 1)
        if (c.box.h > cur) { val d = (c.box.h - cur) / (last - c.row); for (r in c.row until last) rowH[r] += d }
    }
    // table height distribution
    val hSpec = s.height
    val gridBase = rowH.sum() + spV * (nRows + 1)
    var totalH = gridBase
    // a percentage height counts when the parent's height is definite (reCAPTCHA's `display: table; height: 100%` centres its cell in the frame)
    val hPx: Double? = if (hSpec is Len.Abs && hSpec.pct == 0.0) hSpec.px else if (hSpec is Len.Abs && hSpec.pct > 0.0) definitePercentBase(box)?.let { hSpec.resolve(it) } else null
    if (hPx != null) {
        val want = (if (s.borderBoxSizing) hPx - extraV else hPx) - (topCaps + bottomCaps).sumOf { it.h + it.mt + it.mb }
        if (want > totalH && nRows > 0) { val d = (want - totalH) / nRows; for (i in 0 until nRows) rowH[i] += d; totalH = want }
    }
    // row positions
    val rowY = DoubleArray(nRows)
    var yy = spV
    for (i in 0 until nRows) { rowY[i] = yy; yy += rowH[i] + spV }
    info.rowHeights = rowH; info.rowY = rowY

    // ---- position row groups / rows / cells
    val gridTop = y
    for ((gb, range) in g.groups) {
        if (range.isEmpty()) continue
        gb.x = 0.0; gb.y = gridTop + rowY[range.first] - 0.0; gb.w = contentW
        gb.h = rowY[range.last] + rowH[range.last] - rowY[range.first]
        gb.mt = 0.0; gb.mb = 0.0; gb.ml = 0.0; gb.mr = 0.0; gb.bt = 0.0; gb.bb = 0.0; gb.bl = 0.0; gb.br = 0.0; gb.pt = 0.0; gb.pb = 0.0; gb.pl = 0.0; gb.pr = 0.0
    }
    val groupOf = HashMap<BlockBox, BlockBox>()
    for ((gb, range) in g.groups) for (i in range) groupOf[g.rowBoxes[i]] = gb
    for ((i, r) in g.rowBoxes.withIndex()) {
        val gb = groupOf[r]
        r.mt = 0.0; r.mb = 0.0; r.ml = 0.0; r.mr = 0.0; r.bt = 0.0; r.bb = 0.0; r.bl = 0.0; r.br = 0.0; r.pt = 0.0; r.pb = 0.0; r.pl = 0.0; r.pr = 0.0
        r.x = 0.0; r.w = contentW
        r.y = if (gb != null) rowY[i] - rowY[g.groups.first { it.first === gb }.second.first] else gridTop + rowY[i]
        r.h = rowH[i]
    }
    for (c in g.cells) {
        val b = c.box
        val last = min(nRows, c.row + c.rs)
        val cellH = (c.row until last).sumOf { rowH[it] } + spV * (last - c.row - 1)
        val spanW = (c.col until min(n, c.col + c.cs)).sumOf { colW[it] } + spH * (min(n, c.col + c.cs) - c.col - 1)
        // vertical alignment via extra top padding
        val al = b.style.verticalAlignKw
        var extra = 0.0
        val natural = b.h
        if (cellH > natural) {
            extra = when (al) {
                "middle" -> (cellH - natural) / 2
                "bottom" -> cellH - natural
                "baseline" -> if (c.rs == 1) max(0.0, rowBaseline[c.row] - (b.baselineOffset ?: b.h)) else 0.0
                else -> 0.0
            }
        } else if (al == "baseline" && c.rs == 1) extra = max(0.0, rowBaseline[c.row] - (b.baselineOffset ?: b.h))
        if (b.style.let { it.isPositioned || it.transform.isNotEmpty() || it.filter != "none" || it.contain.contains("paint") || it.contain.contains("layout") }) {
            // a containing block for positioned descendants: they depend on its final height, so lay it out again
            b.padExtraTop = extra
            layoutBlock(b, spanW, FloatCtx(), 0.0, 0.0, forceBfc = true, fixedW = spanW, fixedH = cellH)
            b.padExtraTop = 0.0
        } else stretchCell(b, extra, cellH)
        b.x = colX[c.col]
        b.y = 0.0
        // y relative to the row's content origin; for rowspan cells relative to their first row
        b.mt = 0.0; b.mb = 0.0; b.ml = 0.0; b.mr = 0.0
    }
    // after-bottom captions
    var bottom = gridTop + gridBase.let { rowY.lastOrNull()?.let { ly -> ly + rowH.last() + spV } ?: spV }
    if (totalH > gridBase) bottom = gridTop + totalH
    for (cap in bottomCaps) { layoutBlock(cap, contentW, FloatCtx(), 0.0, 0.0, forceBfc = true, fixedW = contentW - cap.ml - cap.mr); cap.x = cap.ml; cap.y = bottom + cap.mt; bottom += cap.h + cap.mt + cap.mb }
    box.h = bottom + extraV
    box.scrollH = box.h
    // nested abspos with table as CB are not supported separately; relative offset
    applyRelativePublic(box, cbW)
}

/**
 * What laying the cell out again at the same width with [extra] top padding and border-box height [cellH] would give: its content
 * depends only on its width (a cell's height is no percentage base here), and positions are relative to its content box, so the
 * extra padding moves everything down. Laying out again instead doubled the work per level of nested tables (2^depth).
 */
private fun stretchCell(b: BlockBox, extra: Double, cellH: Double) {
    b.pt += extra
    b.baselineOffset = b.baselineOffset?.let { it + extra }; b.lastBaselineOffset = b.lastBaselineOffset?.let { it + extra }
    val vPad = b.pt + b.pb + b.bt + b.bb
    b.scrollH += extra
    b.h = max(cellH, vPad)
}

private fun cellDeclaredHeight(b: BlockBox): Double {
    val h = b.style.height
    if (h is Len.Abs && h.pct == 0.0) return h.px.let { if (b.style.borderBoxSizing) it else it + b.pt + b.pb + b.bt + b.bb }
    return 0.0
}

private fun LayoutEngine.fixedColumns(g: TGrid, avail: Double): Pair<DoubleArray, DoubleArray> {
    val n = g.cols
    val w = DoubleArray(n) { 0.0 }
    // widths from <col> and first-row cells
    for (i in 0 until min(n, g.colBoxes.size)) g.colBoxes[i]?.style?.width?.let { if (it is Len.Abs && it.pct == 0.0) w[i] = it.px else if (it is Len.Abs) w[i] = avail * it.pct / 100 }
    for (c in g.cells.filter { it.row == 0 }) {
        val sw = c.box.style.width
        if (sw is Len.Abs) {
            val ww = if (sw.pct != 0.0) avail * sw.pct / 100 else sw.px + if (c.box.style.borderBoxSizing) 0.0 else (c.box.pl + c.box.pr + c.box.bl + c.box.br)
            val per = ww / c.cs
            for (i in c.col until min(n, c.col + c.cs)) if (w[i] == 0.0) w[i] = per
        }
    }
    val set = w.sum(); val unset = w.count { it == 0.0 }
    if (unset > 0) { val each = max(0.0, avail - set) / unset; for (i in 0 until n) if (w[i] == 0.0) w[i] = each }
    return w to w
}

/** Collapsed borders model: each grid line gets max width; cells/table store half widths. */
private fun LayoutEngine.collapseBorders(table: BlockBox, g: TGrid) {
    fun bw(st: String, w: Double) = if (st == "none" || st == "hidden") 0.0 else w
    val ts = table.style
    var maxTop = ts.borderTopWidth; var maxBottom = ts.borderBottomWidth; var maxLeft = ts.borderLeftWidth; var maxRight = ts.borderRightWidth
    for (c in g.cells) {
        val b = c.box
        // a table laid out again must start from the cells' own borders, not from what the last layout collapsed them to (resolveBox
        // would give the halved results back as the cells' widths, so every layout of the same table came out a little different)
        b.collapseOverride = false
        resolveBox(b, 0.0)
        // collapse with neighbours: take max of own and table at the edges; between cells take max of shared edges
        if (c.col == 0) maxLeft = max(maxLeft, b.bl)
        if (c.col + c.cs >= g.cols) maxRight = max(maxRight, b.br)
        if (c.row == 0) maxTop = max(maxTop, b.bt)
        if (c.row + c.rs >= g.rowBoxes.size) maxBottom = max(maxBottom, b.bb)
    }
    table.bl = maxLeft / 2; table.br = maxRight / 2; table.bt = maxTop / 2; table.bb = maxBottom / 2
    // interior: shared edges use max(left cell's right, right cell's left)
    val at = HashMap<Long, Cell>()
    for (c in g.cells) for (r in c.row until c.row + c.rs) for (cc in c.col until c.col + c.cs) at[r.toLong() * 100000 + cc] = c
    for (c in g.cells) {
        val b = c.box
        var l = b.bl; var r = b.br; var t = b.bt; var bo = b.bb
        // left neighbour
        if (c.col > 0) { at[c.row.toLong() * 100000 + c.col - 1]?.let { l = max(l, it.box.br) } }
        if (c.col + c.cs < g.cols) { at[c.row.toLong() * 100000 + c.col + c.cs]?.let { r = max(r, it.box.bl) } }
        if (c.row > 0) { at[(c.row - 1).toLong() * 100000 + c.col]?.let { t = max(t, it.box.bb) } }
        if (c.row + c.rs < g.rowBoxes.size) { at[(c.row + c.rs).toLong() * 100000 + c.col]?.let { bo = max(bo, it.box.bt) } }
        c.box.collapsedL = if (c.col == 0) maxLeft else l; c.box.collapsedR = if (c.col + c.cs >= g.cols) maxRight else r
        c.box.collapsedT = if (c.row == 0) maxTop else t; c.box.collapsedB = if (c.row + c.rs >= g.rowBoxes.size) maxBottom else bo
    }
    for (c in g.cells) { val b = c.box; b.collapseOverride = true }
}
