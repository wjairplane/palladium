package app.palladium.engine.layout

import app.palladium.engine.css.*
import kotlin.math.*

private class GTrack(val min: Track, val max: Track) {
    var base = 0.0
    var limit = 0.0
    var fr = 0.0
    var isFr = false
    var autoMin = false; var autoMax = false
    var minContentMin = false; var maxContentMax = false; var minContentMax = false
    var fitContent: Len? = null
}

private class GItem(val box: Box) {
    var rowStart = -1; var rowEnd = -1; var colStart = -1; var colEnd = -1   // line indices
    var rowSpan = 1; var colSpan = 1
    var rowDef = false; var colDef = false
    val style get() = box.style
}

private class GridPlacement(val items: List<GItem>, val columns: List<Track>, val rows: List<Track>)

private fun expand(template: GridTemplate?, avail: Double?, gap: Double, u: UnitCtx, autoTracks: List<Track>): Pair<MutableList<Track>, MutableList<MutableList<String>>> {
    val tracks = ArrayList<Track>(); val names = ArrayList<MutableList<String>>()
    if (template == null) return tracks to names
    var pendingNames = ArrayList<String>()
    var ti = 0
    for ((i, t) in template.tracks.withIndex()) {
        val lineNames = template.lineNames.getOrNull(i) ?: emptyList()
        if (t is Track.Repeat) {
            var count = t.count
            if (t.kind != "n") {
                val inner = t.tracks
                var fixedSum = 0.0
                for (x in inner) fixedSum += when (x) { is Track.Fixed -> x.len.resolve(avail ?: 0.0); is Track.MinMax -> (x.min as? Track.Fixed)?.len?.resolve(avail ?: 0.0) ?: (x.max as? Track.Fixed)?.len?.resolve(avail ?: 0.0) ?: 0.0; else -> 0.0 }
                val per = fixedSum + gap * inner.size
                count = if (avail == null || per <= 0) 1 else max(1, floor((avail + gap) / per).toInt())
            }
            repeat(count) { for ((k, x) in t.tracks.withIndex()) {
                names.add((if (k == 0) (pendingNames + lineNames).toMutableList() else (t.names.getOrNull(k)?.toMutableList() ?: mutableListOf()))); pendingNames = ArrayList()
                tracks.add(x) } }
            if (t.names.size > t.tracks.size) pendingNames.addAll(t.names[t.tracks.size])
        } else {
            names.add((pendingNames + lineNames).toMutableList()); pendingNames = ArrayList()
            tracks.add(t)
        }
    }
    names.add((pendingNames + (template.lineNames.getOrNull(template.tracks.size) ?: emptyList())).toMutableList())
    return tracks to names
}

private fun toG(t: Track, pct: Double?): GTrack {
    fun sizingFunction(track: Track): Track = when {
        pct == null && track is Track.Fixed && track.len.hasPct -> Track.Kw("auto")
        pct == null && track is Track.FitContent && track.len.hasPct -> Track.Kw("max-content")
        else -> track
    }
    val g = if (t is Track.MinMax) GTrack(sizingFunction(t.min), sizingFunction(t.max))
        else sizingFunction(t).let { GTrack(it, it) }
    // min sizing function
    when (val m = g.min) {
        is Track.Fixed -> { g.base = m.len.resolve(pct ?: 0.0) }
        is Track.Kw -> { if (m.name == "auto") g.autoMin = true else g.minContentMin = true }
        is Track.Fr -> g.autoMin = true
        is Track.FitContent -> { g.autoMin = true }
        else -> g.autoMin = true
    }
    when (val m = g.max) {
        is Track.Fixed -> { g.limit = m.len.resolve(pct ?: 0.0) }
        is Track.Fr -> { g.isFr = true; g.fr = m.fr; g.limit = Double.POSITIVE_INFINITY }
        is Track.Kw -> { g.limit = Double.POSITIVE_INFINITY; if (m.name == "auto") g.autoMax = true else if (m.name == "max-content") g.maxContentMax = true else g.minContentMax = true }
        is Track.FitContent -> { g.limit = Double.POSITIVE_INFINITY; g.fitContent = m.len; g.autoMax = true }
        else -> { g.limit = Double.POSITIVE_INFINITY; g.autoMax = true }
    }
    if (g.max is Track.Fixed && g.base > g.limit) g.limit = g.base
    return g
}

private fun LayoutEngine.placeGridItems(box: BlockBox, contentW: Double?, fixedContentH: Double?, colGap: Double, rowGap: Double): GridPlacement {
    val s = box.style
    val u = UnitCtx(s.fontSize, 16.0, vw, vh)

    // ---- tracks
    var (colTracks, colNames) = expand(s.gridTemplateColumns, contentW, colGap, u, s.gridAutoColumns)
    var (rowTracks, rowNames) = expand(s.gridTemplateRows, fixedContentH, rowGap, u, s.gridAutoRows)
    val areas = s.gridTemplateAreas
    if (areas != null) {
        while (rowTracks.size < areas.size) { rowTracks.add(s.gridAutoRows.getOrElse(0) { Track.Kw("auto") }); rowNames.add(mutableListOf()) }
        val cn = areas.maxOfOrNull { it.size } ?: 0
        while (colTracks.size < cn) { colTracks.add(s.gridAutoColumns.getOrElse(0) { Track.Kw("auto") }); colNames.add(mutableListOf()) }
    }
    while (colNames.size < colTracks.size + 1) colNames.add(mutableListOf())
    while (rowNames.size < rowTracks.size + 1) rowNames.add(mutableListOf())
    // area names become line names: name-start / name-end
    val areaRects = HashMap<String, IntArray>() // r0,r1,c0,c1 (line indices)
    areas?.forEachIndexed { r, row -> row.forEachIndexed { c, name -> if (name != ".") { val a = areaRects.getOrPut(name) { intArrayOf(r, r + 1, c, c + 1) }; a[0] = min(a[0], r); a[1] = max(a[1], r + 1); a[2] = min(a[2], c); a[3] = max(a[3], c + 1) } } }
    for ((name, a) in areaRects) {
        rowNames.getOrNull(a[0])?.add("$name-start"); rowNames.getOrNull(a[1])?.add("$name-end")
        colNames.getOrNull(a[2])?.add("$name-start"); colNames.getOrNull(a[3])?.add("$name-end")
    }

    // ---- collect items
    val items = ArrayList<GItem>()
    for (c in box.children) {
        if (!c.isOutOfFlow) items.add(GItem(c))
    }
    items.sortWith(compareBy { it.box.style.order })

    // ---- resolve line positions
    fun lineIndex(names: List<List<String>>, tok: String, ordinalIn: Int, from: Int, backward: Boolean = false): Int? {
        val (nm, k) = Scan.splitWs(tok.trim()).let { p -> if (p.size == 2 && p[0].toIntOrNull() != null) p[1] to p[0].toInt() else if (p.size == 2 && p[1].toIntOrNull() != null) p[0] to p[1].toInt() else p[0] to 1 }
        var count = 0
        val range = if (backward) (from downTo 0) else (from until names.size)
        for (i in range) if (nm in names[i]) { count++; if (count == k) return i }
        // implicit lines from area names with -start/-end suffix
        return null
    }
    fun resolveAxis(startS: String, endS: String, names: List<List<String>>, trackCount: Int, isRow: Boolean): Triple<Int, Int, Boolean> { // start,end(excl line), definite  (-1 when auto)
        val a = startS.trim(); val b = endS.trim()
        fun parseLine(t: String, defaultSpanBase: Int? = null): Pair<Int?, Int?> { // (line, span)
            if (t == "auto" || t.isEmpty()) return null to null
            if (t.startsWith("span")) { val r = t.removePrefix("span").trim(); return null to (r.toIntOrNull() ?: 1) }
            t.toIntOrNull()?.let { n -> return (if (n > 0) n - 1 else trackCount + n + 1) to null }
            // named line or area
            val full = t
            lineIndex(names, full, 1, 0)?.let { return it to null }
            // `name` alone may refer to area: name-start / name-end
            return null to null
        }
        var (sl, ss) = parseLine(a)
        var (el, es) = parseLine(b)
        // single area name for both start and end
        if (a == b && sl == null && ss == null) {
            val ar = areaRects[a]
            if (ar != null) return if (isRow) Triple(ar[0], ar[1], true) else Triple(ar[2], ar[3], true)
        }
        if (sl == null && ss == null && a != "auto" && a.isNotEmpty()) {
            areaRects[a]?.let { ar -> sl = if (isRow) ar[0] else ar[2] }
            if (sl == null) lineIndex(names, "$a-start", 1, 0)?.let { sl = it }
        }
        if (el == null && es == null && b != "auto" && b.isNotEmpty()) {
            areaRects[b]?.let { ar -> el = if (isRow) ar[1] else ar[3] }
            if (el == null) lineIndex(names, "$b-end", 1, 0)?.let { el = it }
        }
        val span = ss ?: es ?: 1
        return when {
            sl != null && el != null -> if (el!! > sl!!) Triple(sl!!, el!!, true) else Triple(min(sl!!, el!!), max(sl!!, el!!).let { if (it == min(sl!!, el!!)) it + 1 else it }, true)
            sl != null -> Triple(sl!!, sl!! + span, true)
            el != null -> Triple(max(0, el!! - span), el!!, true)
            else -> Triple(-1, -1 + span, false).let { Triple(-1, span, false) }
        }
    }
    for (it in items) {
        val st = it.style
        val (cs, ce, cd) = resolveAxis(st.gridColumnStart, st.gridColumnEnd, colNames, colTracks.size, false)
        val (rs, re, rd) = resolveAxis(st.gridRowStart, st.gridRowEnd, rowNames, rowTracks.size, true)
        it.colDef = cd; it.rowDef = rd
        if (cd) { it.colStart = cs; it.colEnd = ce; it.colSpan = ce - cs } else it.colSpan = ce
        if (rd) { it.rowStart = rs; it.rowEnd = re; it.rowSpan = re - rs } else it.rowSpan = re
    }

    // ---- auto placement
    val occupied = HashSet<Long>()
    fun key(r: Int, c: Int) = r.toLong() * 100000 + c
    fun free(r: Int, c: Int, rs: Int, cs: Int): Boolean { for (i in r until r + rs) for (j in c until c + cs) if (key(i, j) in occupied) return false; return true }
    fun mark(r: Int, c: Int, rs: Int, cs: Int) { for (i in r until r + rs) for (j in c until c + cs) occupied.add(key(i, j)) }
    val flowRow = !s.gridAutoFlow.startsWith("column")
    val dense = s.gridAutoFlow.contains("dense")
    var maxCol = colTracks.size; var maxRow = rowTracks.size
    // 1. fully definite
    for (it in items) if (it.rowDef && it.colDef) { mark(it.rowStart, it.colStart, it.rowSpan, it.colSpan); maxRow = max(maxRow, it.rowEnd); maxCol = max(maxCol, it.colEnd) }
    // 2. definite in the major axis... then 3. auto
    var curR = 0; var curC = 0
    val explicitCols = max(colTracks.size, 1); val explicitRows = max(rowTracks.size, 1)
    for (it in items) {
        if (it.rowDef && it.colDef) continue
        if (flowRow) {
            if (it.rowDef) {
                // definite row, auto column
                var c = if (dense) 0 else if (curR == it.rowStart) curC else 0
                while (!free(it.rowStart, c, it.rowSpan, it.colSpan)) c++
                it.colStart = c; it.colEnd = c + it.colSpan; it.colDef = true
                if (!dense) { curR = it.rowStart; curC = c + it.colSpan }
            } else if (it.colDef) {
                // definite column, auto row: advance row
                if (!dense) { if (curC > it.colStart) curR++; curC = it.colStart } else curR = 0
                var r = if (dense) 0 else curR
                while (!free(r, it.colStart, it.rowSpan, it.colSpan)) r++
                it.rowStart = r; it.rowEnd = r + it.rowSpan; it.rowDef = true
                if (!dense) { curR = r; curC = it.colStart + it.colSpan }
            } else {
                if (dense) { curR = 0; curC = 0 }
                while (true) {
                    if (curC + it.colSpan > explicitCols && curC > 0 && !(it.colSpan > explicitCols)) { curR++; curC = 0; continue }
                    if (free(curR, curC, it.rowSpan, it.colSpan)) break
                    curC++
                    if (curC + it.colSpan > explicitCols && !(it.colSpan > explicitCols)) { curR++; curC = 0 }
                }
                it.rowStart = curR; it.rowEnd = curR + it.rowSpan; it.colStart = curC; it.colEnd = curC + it.colSpan
                it.rowDef = true; it.colDef = true
                curC += it.colSpan
            }
        } else {
            if (it.colDef) {
                var r = if (dense) 0 else if (curC == it.colStart) curR else 0
                while (!free(r, it.colStart, it.rowSpan, it.colSpan)) r++
                it.rowStart = r; it.rowEnd = r + it.rowSpan; it.rowDef = true
                if (!dense) { curC = it.colStart; curR = r + it.rowSpan }
            } else if (it.rowDef) {
                if (!dense) { if (curR > it.rowStart) curC++; curR = it.rowStart } else curC = 0
                var c = if (dense) 0 else curC
                while (!free(it.rowStart, c, it.rowSpan, it.colSpan)) c++
                it.colStart = c; it.colEnd = c + it.colSpan; it.colDef = true
                if (!dense) { curC = c; curR = it.rowStart + it.rowSpan }
            } else {
                if (dense) { curR = 0; curC = 0 }
                while (true) {
                    if (curR + it.rowSpan > explicitRows && curR > 0 && !(it.rowSpan > explicitRows)) { curC++; curR = 0; continue }
                    if (free(curR, curC, it.rowSpan, it.colSpan)) break
                    curR++
                    if (curR + it.rowSpan > explicitRows && !(it.rowSpan > explicitRows)) { curC++; curR = 0 }
                }
                it.rowStart = curR; it.rowEnd = curR + it.rowSpan; it.colStart = curC; it.colEnd = curC + it.colSpan
                it.rowDef = true; it.colDef = true
                curR += it.rowSpan
            }
        }
        mark(it.rowStart, it.colStart, it.rowSpan, it.colSpan)
        maxRow = max(maxRow, it.rowEnd); maxCol = max(maxCol, it.colEnd)
    }
    // negative/auto start lines below 0 not supported
    // implicit tracks
    var ai = 0
    while (colTracks.size < maxCol) { colTracks.add(s.gridAutoColumns[ai % s.gridAutoColumns.size]); ai++ }
    ai = 0
    while (rowTracks.size < maxRow) { rowTracks.add(s.gridAutoRows[ai % s.gridAutoRows.size]); ai++ }
    return GridPlacement(items, colTracks, rowTracks)
}

internal fun LayoutEngine.gridIntrinsic(box: BlockBox, min: Boolean): Double {
    val gap = max(0.0, box.style.columnGap.resolve(0.0))
    val placement = placeGridItems(box, null, null, gap, 0.0)
    val tracks = placement.columns.map { toG(it, null) }
    val sizes = DoubleArray(tracks.size) {
        val track = tracks[it]
        if (!min && track.limit.isFinite()) track.limit else track.base
    }
    val spanningFlexible = ArrayList<GItem>()
    for (item in placement.items.sortedBy { it.colSpan }) {
        val span = item.colStart until item.colEnd
        val hasFlexibleTrack = span.any { tracks[it].isFr }
        if (!min && hasFlexibleTrack) spanningFlexible.add(item)
        val intrinsic = span.filter { i ->
            val track = tracks[i]
            (!hasFlexibleTrack || track.isFr) &&
                (track.autoMin || track.minContentMin || !min && (track.autoMax || track.maxContentMax || track.minContentMax))
        }
        if (intrinsic.isEmpty()) continue
        val useMax = intrinsic.any {
            val track = tracks[it]
            (track.min as? Track.Kw)?.name == "max-content" ||
                !min && !hasFlexibleTrack && (track.autoMax || track.maxContentMax)
        }
        val minContribution = outerMin(item.box)
        val contribution = if (useMax) outerMax(item.box) else minContribution
        val gaps = gap * (item.colSpan - 1)
        // A spanning item first uses the space already occupied by tracks and gutters.
        val covered = gaps + span.sumOf { sizes[it] }
        val extra = max(0.0, contribution - covered)
        val factors = intrinsic.sumOf { tracks[it].fr }
        for (i in intrinsic) {
            val track = tracks[i]
            val share = track.fr / max(1.0, factors) + max(0.0, 1.0 - factors) / intrinsic.size
            val grown = sizes[i] + extra * share
            val fitLimit = track.fitContent
            sizes[i] = if (useMax && fitLimit != null) {
                // Fit-content caps max-content growth, with room for the intrinsic minimum.
                val minimum = sizes[i] + max(0.0, minContribution - covered) * share
                max(minimum, min(grown, fitLimit.resolve(0.0)))
            } else grown
        }
    }
    if (!min) {
        var fraction = tracks.indices.maxOfOrNull { i ->
            if (tracks[i].isFr) sizes[i] / max(1.0, tracks[i].fr) else 0.0
        } ?: 0.0
        for (item in spanningFlexible) {
            val span = item.colStart until item.colEnd
            val fixed = span.sumOf { if (tracks[it].isFr) 0.0 else sizes[it] }
            val factors = span.sumOf { tracks[it].fr }
            val space = outerMax(item.box) - gap * (item.colSpan - 1) - fixed
            fraction = max(fraction, space / max(1.0, factors))
        }
        for (i in tracks.indices) if (tracks[i].isFr) sizes[i] = max(sizes[i], fraction * tracks[i].fr)
    }
    return sizes.sum() + gap * max(0, sizes.size - 1)
}

internal fun LayoutEngine.layoutGrid(box: BlockBox, contentW: Double, fixedContentH: Double?): Double {
    val s = box.style
    val colGap = s.columnGap.resolve(contentW)
    val rowGap = s.rowGap.resolve(fixedContentH ?: 0.0)
    val placement = placeGridItems(box, contentW, fixedContentH, colGap, rowGap)
    val items = placement.items
    val colTracks = placement.columns
    val rowTracks = placement.rows
    for (c in box.children) {
        if (c.isOutOfFlow) registerAbs(box, c, 0.0, 0.0)
        else resolveBox(c, contentW)
    }
    val nCols = colTracks.size; val nRows = rowTracks.size
    if (nCols == 0 || nRows == 0) return fixedContentH ?: 0.0

    // auto-fit: collapse empty tracks
    val gridCols = colTracks.map { toG(it, contentW) }
    val gridRows = rowTracks.map { toG(it, fixedContentH ?: 0.0) }

    // ---- size tracks (columns)
    // an item's height at a column width, laid out once: rows need it for their min and their max contribution, in several passes
    val heightAt = java.util.IdentityHashMap<Box, DoubleArray>()
    fun contribution(it: GItem, horizontal: Boolean, kind: String, colSizes: DoubleArray?): Double {
        val b = it.box
        return if (horizontal) when (kind) { "min" -> outerMin(b); else -> outerMax(b) }
        else {
            // height at the item's column width
            val w = (it.colStart until it.colEnd).sumOf { colSizes!![it] } + colGap * (it.colSpan - 1)
            heightAt[b]?.let { c -> if (c[0] == w) return c[1] }
            val bb = b
            val h = if (bb is BlockBox) { layoutBlock(bb, w, FloatCtx(), 0.0, 0.0, forceBfc = true, fixedW = max(0.0, w - bb.ml - bb.mr)); bb.h + bb.mt + bb.mb }
            else if (bb is ReplacedBox) { sizeReplaced(bb, w); bb.h + bb.mt + bb.mb } else 0.0
            heightAt[b] = doubleArrayOf(w, h)
            h
        }
    }
    fun sizeTracks(tracks: List<GTrack>, horizontal: Boolean, avail: Double?, gap: Double, colSizes: DoubleArray?): DoubleArray {
        val n = tracks.size
        val sizes = DoubleArray(n)
        // initialize
        for (i in 0 until n) { sizes[i] = tracks[i].base }
        val limits = DoubleArray(n) { tracks[it].limit }
        // items spanning exactly one track first, then ascending span
        val rel = items.filter { (if (horizontal) it.colSpan else it.rowSpan) >= 1 }.sortedBy { if (horizontal) it.colSpan else it.rowSpan }
        for (it in rel) {
            val st = if (horizontal) it.colStart else it.rowStart; val en = if (horizontal) it.colEnd else it.rowEnd
            val span = en - st
            val trs = (st until en).map { tracks[it] }
            if (trs.any { it.isFr } && span > 1) continue
            // does item span any intrinsic track?
            val needsMin = trs.any { it.autoMin || it.minContentMin }
            val needsMax = trs.any { it.autoMax || it.maxContentMax || it.minContentMax || it.autoMin }
            if (!needsMin && !needsMax) continue
            val minC = if (needsMin) contribution(it, horizontal, "min", colSizes) else 0.0
            val maxC = if (needsMax) contribution(it, horizontal, "max", colSizes) else 0.0
            val gaps = gap * (span - 1)
            if (needsMin) {
                val flexible = (st until en).filter { tracks[it].autoMin || tracks[it].minContentMin }
                val cur = (st until en).sumOf { sizes[it] } + gaps
                val need = minC - cur
                if (need > 0 && flexible.isNotEmpty()) for (i in flexible) sizes[i] += need / flexible.size
            }
            if (needsMax) {
                // growth limits for auto-max tracks (infinite) become max contribution
                val flexible = (st until en).filter { tracks[it].autoMax || tracks[it].maxContentMax || tracks[it].minContentMax }
                for (i in flexible) {
                    val share = (maxC - gaps) / span
                    if (limits[i].isInfinite()) limits[i] = max(sizes[i], share) else limits[i] = max(limits[i], share)
                }
                // auto min tracks whose max is a fixed value are bounded by limits
            }
        }
        for (i in 0 until n) { if (limits[i].isInfinite()) limits[i] = sizes[i]; if (limits[i] < sizes[i]) limits[i] = sizes[i] }
        // fit-content clamp
        for (i in 0 until n) tracks[i].fitContent?.let { fc -> limits[i] = min(limits[i], max(sizes[i], fc.resolve(avail ?: 0.0))) }
        // auto tracks use growth limit when min-content max / max-content max / auto: base grows to limit during maximize
        val gapsTotal = gap * (n - 1)
        val frTotal = tracks.sumOf { if (it.isFr) it.fr else 0.0 }
        var used = sizes.sum() + gapsTotal
        if (avail != null) {
            // maximize tracks
            var free = avail - used
            if (free > 0) {
                val growable = (0 until n).filter { !tracks[it].isFr }
                var rem = free
                // distribute equally, capped by limits
                var guard = 0
                while (rem > 0.001 && guard++ < 50) {
                    val g = growable.filter { sizes[it] < limits[it] - 0.001 }
                    if (g.isEmpty()) break
                    val per = rem / g.size
                    var spent = 0.0
                    for (i in g) { val add = min(per, limits[i] - sizes[i]); sizes[i] += add; spent += add }
                    rem -= spent
                    if (spent < 0.001) break
                }
            }
        } else {
            for (i in 0 until n) if (!tracks[i].isFr) sizes[i] = max(sizes[i], limits[i].let { if (it.isInfinite()) sizes[i] else it })
        }
        // flexible tracks
        if (frTotal > 0) {
            used = (0 until n).sumOf { if (tracks[it].isFr) 0.0 else sizes[it] } + gapsTotal
            val leftover: Double
            val frSizes: DoubleArray
            if (avail != null) {
                leftover = max(0.0, avail - used)
                var fraction = if (frTotal < 1) leftover * 1.0 / 1.0 / max(frTotal, 1.0) else leftover / frTotal
                // ensure tracks' minimum content
                val frIdx = (0 until n).filter { tracks[it].isFr }
                var fixedFr = HashSet<Int>()
                var guard = 0
                var rem = leftover; var remFr = frTotal
                while (guard++ < 20) {
                    fraction = if (remFr < 1.0 && remFr > 0) rem / 1.0 else if (remFr > 0) rem / remFr else 0.0
                    var changed = false
                    for (i in frIdx) if (i !in fixedFr) {
                        // only a track whose minimum is auto (a plain `1fr`) is held at its items' min-content; minmax(0, 1fr) may shrink below it
                        val minC = if (!tracks[i].autoMin && !tracks[i].minContentMin) tracks[i].base else (items.filter { (if (horizontal) it.colStart <= i && i < it.colEnd && it.colSpan == 1 else it.rowStart <= i && i < it.rowEnd && it.rowSpan == 1) }.maxOfOrNull { contribution(it, horizontal, "min", colSizes) } ?: 0.0)
                        val sz = tracks[i].fr * fraction
                        if (sz < minC) { sizes[i] = minC; fixedFr.add(i); rem -= minC; remFr -= tracks[i].fr; changed = true }
                    }
                    if (!changed) break
                }
                for (i in frIdx) if (i !in fixedFr) sizes[i] = tracks[i].fr * fraction.coerceAtLeast(0.0)
            } else {
                // indefinite: size to max-content of items, then scale by fr
                var fraction = 0.0
                for (i in 0 until n) if (tracks[i].isFr) {
                    val mx = items.filter { (if (horizontal) it.colStart <= i && i < it.colEnd && it.colSpan == 1 else it.rowStart <= i && i < it.rowEnd && it.rowSpan == 1) }.maxOfOrNull { contribution(it, horizontal, "max", colSizes) } ?: 0.0
                    fraction = max(fraction, mx / max(tracks[i].fr, 1.0).let { if (tracks[i].fr < 1) 1.0 else tracks[i].fr })
                }
                for (i in 0 until n) if (tracks[i].isFr) sizes[i] = tracks[i].fr * fraction
            }
        }
        return sizes
    }

    val colSizes = sizeTracks(gridCols, true, contentW, colGap, null)
    // auto-fit collapse: handled implicitly (empty tracks keep their fixed sizes) - collapse them
    val tmpl = s.gridTemplateColumns?.tracks?.firstOrNull() as? Track.Repeat
    if (tmpl != null && tmpl.kind == "auto-fit") {
        val used = BooleanArray(nCols); for (it in items) for (c in it.colStart until it.colEnd) used[c] = true
        for (i in 0 until nCols) if (!used[i]) colSizes[i] = 0.0
    }
    // stretch auto tracks to fill container (justify-content normal/stretch)
    fun stretchAuto(tracks: List<GTrack>, sizes: DoubleArray, avail: Double?, gap: Double, align: String) {
        if (avail == null) return
        if (align != "normal" && align != "stretch") return
        val auto = tracks.indices.filter { tracks[it].autoMax && !tracks[it].isFr && (tracks[it].max as? Track.Kw)?.name.let { n -> n == "auto" || tracks[it].fitContent != null } }
        if (auto.isEmpty()) return
        val used = sizes.sum() + gap * (sizes.size - 1)
        val free = avail - used
        if (free > 0) for (i in auto) sizes[i] += free / auto.size
    }
    stretchAuto(gridCols, colSizes, contentW, colGap, s.justifyContent)
    // rows are sized once the column widths are final (after the auto stretch)
    val rowSizes = sizeTracks(gridRows, false, fixedContentH, rowGap, colSizes)
    stretchAuto(gridRows, rowSizes, fixedContentH, rowGap, s.alignContent)

    // ---- content alignment offsets
    fun contentOffsets(sizes: DoubleArray, avail: Double?, gap: Double, mode: String): Pair<Double, Double> { // start offset, extra gap
        if (avail == null) return 0.0 to 0.0
        val free = avail - (sizes.sum() + gap * (sizes.size - 1))
        if (free <= 0) return 0.0 to 0.0
        return when (mode) {
            "end", "flex-end" -> free to 0.0
            "center" -> free / 2 to 0.0
            "space-between" -> if (sizes.size > 1) 0.0 to free / (sizes.size - 1) else 0.0 to 0.0
            "space-around" -> (free / sizes.size / 2) to (free / sizes.size)
            "space-evenly" -> (free / (sizes.size + 1)) to (free / (sizes.size + 1))
            else -> 0.0 to 0.0
        }
    }
    val (cOff, cExtra) = contentOffsets(colSizes, contentW, colGap, s.justifyContent)
    val (rOff, rExtra) = contentOffsets(rowSizes, fixedContentH, rowGap, s.alignContent)
    val colPos = DoubleArray(nCols); val rowPos = DoubleArray(nRows)
    var p = cOff; for (i in 0 until nCols) { colPos[i] = p; p += colSizes[i] + colGap + cExtra }
    p = rOff; for (i in 0 until nRows) { rowPos[i] = p; p += rowSizes[i] + rowGap + rExtra }

    // ---- place items
    for (it in items) {
        val b = it.box
        val x0 = colPos[it.colStart]; val y0 = rowPos[it.rowStart]
        val aw = (it.colStart until it.colEnd).sumOf { colSizes[it] } + (colGap + cExtra) * (it.colSpan - 1)
        val ah = (it.rowStart until it.rowEnd).sumOf { rowSizes[it] } + (rowGap + rExtra) * (it.rowSpan - 1)
        val st = b.style
        val ja = (if (st.justifySelf == "auto" || st.justifySelf == "normal") s.justifyItems else st.justifySelf).let { if (it == "normal" || it == "auto" || it == "legacy") (if (b is ReplacedBox) "start" else "stretch") else it }
        val aa = (if (st.alignSelf == "auto" || st.alignSelf == "normal") s.alignItems else st.alignSelf).let { if (it == "normal" || it == "auto") (if (b is ReplacedBox) "start" else "stretch") else it }
        val hasW = st.width !is Len.Auto; val hasH = st.height !is Len.Auto
        val availW = aw - b.ml - b.mr; val availH = ah - b.mt - b.mb
        var w: Double? = if (ja == "stretch" && !hasW && !b.autoML && !b.autoMR) max(0.0, availW) else null
        var h: Double? = if (aa == "stretch" && !hasH && !b.autoMT && !b.autoMB) max(0.0, availH) else null
        when (b) {
            is BlockBox -> {
                if (w == null && !hasW) w = min(max(minContent(b) + b.pl + b.pr + b.bl + b.br, availW), maxContent(b) + b.pl + b.pr + b.bl + b.br)
                layoutBlock(b, aw, FloatCtx(), 0.0, 0.0, forceBfc = true, fixedW = w, fixedH = h)
            }
            is ReplacedBox -> { sizeReplaced(b, aw); if (w != null) { if (!hasH && h == null) b.h = b.h * (w / max(b.w, 0.0001)); b.w = w }; if (h != null) b.h = h }
            else -> {}
        }
        val fw = b.w + b.ml + b.mr; val fh = b.h + b.mt + b.mb
        var dx = when (ja) { "end", "flex-end", "self-end", "right" -> aw - fw; "center" -> (aw - fw) / 2; else -> 0.0 }
        var dy = when (aa) { "end", "flex-end", "self-end" -> ah - fh; "center" -> (ah - fh) / 2; "baseline", "first baseline" -> 0.0; else -> 0.0 }
        if (b.autoML && b.autoMR) dx = max(0.0, (aw - b.w) / 2) - b.ml else if (b.autoML) dx = max(0.0, aw - b.w - b.mr) - b.ml
        if (b.autoMT && b.autoMB) dy = max(0.0, (ah - b.h) / 2) - b.mt else if (b.autoMT) dy = max(0.0, ah - b.h - b.mb) - b.mt
        b.x = x0 + dx + b.ml; b.y = y0 + dy + b.mt
    }
    val total = (if (rowSizes.isEmpty()) 0.0 else rowPos.last() + rowSizes.last())
    return if (fixedContentH != null) fixedContentH else total
}
