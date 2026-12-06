package app.palladium.engine.layout

import app.palladium.engine.css.*
import app.palladium.engine.dom.*

class BoxBuilder(
    private val doc: Document,
    private val styles: Map<Element, ComputedStyle>,
    private val engine: StyleEngine,
    private val res: Resources,
    private val formState: (Element) -> String? = { null },
) {
    /** One style for all text directly in an element (it only inherits): a new one per text node was a fifth of style's allocation. */
    private val textStyles = java.util.IdentityHashMap<ComputedStyle, ComputedStyle>()
    private fun textStyle(cs: ComputedStyle) = textStyles.getOrPut(cs) { ComputedStyle.inheriting(cs, "inline") }
    private class Counter(var value: Int, val owner: Node?)
    private val counters = HashMap<String, ArrayList<Counter>>()
    private var quoteDepth = 0
    val boxOf = java.util.IdentityHashMap<Element, Box>()
    val fixedBoxes = ArrayList<Box>()
    val absBoxes = ArrayList<Box>()

    fun build(): BlockBox? {
        val root = doc.documentElement ?: return null
        val rs = styles[root] ?: return null
        val rootStyle = rs
        val box = BlockBox(rootStyle, root)
        box.kind = Kind.BLOCK
        buildInto(box, root, rootStyle)
        boxOf[root] = box
        finishBlock(box)
        return box
    }

    // ---- display helpers
    private fun blockify(d: String) = when (d) {
        "inline", "inline-block", "run-in", "table-cell", "table-row", "table-caption", "table-row-group", "table-header-group", "table-footer-group", "table-column", "table-column-group" -> "block"
        "inline-flex" -> "flex"; "inline-grid" -> "grid"; "inline-table" -> "table"; else -> d
    }
    private fun effectiveDisplay(e: Element, s: ComputedStyle, parent: ComputedStyle?): String {
        var d = s.display
        if (s.position == "absolute" || s.position == "fixed" || (s.float != "none")) d = blockify(d)
        if (parent != null && (parent.display == "flex" || parent.display == "inline-flex" || parent.display == "grid" || parent.display == "inline-grid")) d = blockify(d)
        if (e.parent === doc) d = blockify(d)
        return d
    }

    private fun isInlineDisplay(d: String) = d == "inline" || d == "inline-block" || d == "inline-flex" || d == "inline-grid" || d == "inline-table" || d == "ruby" || d == "ruby-text"

    // ---- main recursion: append boxes for [e]'s children into [container]
    private fun buildInto(container: BlockBox, e: Element, cs: ComputedStyle) {
        val saved = enterCounters(e, cs)
        val items = ArrayList<Box>()
        // ::before
        pseudo(e, cs, "before")?.let { items.addAll(it) }
        if (e.isHtml("details") && !e.hasAttribute("open")) {
            for (c in e.flatChildren()) if (c is Element && c.isHtml("summary")) { items.addAll(childBoxes(c, cs, container)) ; break }
        } else for (c in e.flatChildren()) {
            when (c) {
                is Text -> if (c.data.isNotEmpty()) items.add(TextBox(textStyle(cs), c, c.data))
                is Element -> items.addAll(childBoxes(c, cs, container))
                else -> {}
            }
        }
        pseudo(e, cs, "after")?.let { items.addAll(it) }
        assemble(container, items, cs)
        leaveCounters(e, saved)
    }

    private fun childBoxes(c: Element, parentStyle: ComputedStyle, container: BlockBox): List<Box> {
        val cs = styles[c] ?: return emptyList()
        if (cs.display == "none") return emptyList()
        val disp = effectiveDisplay(c, cs, parentStyle)
        if (disp == "contents") {
            val out = ArrayList<Box>()
            val saved = enterCounters(c, cs)
            for (g in c.flatChildren()) when (g) {
                is Text -> if (g.data.isNotEmpty()) out.add(TextBox(textStyle(cs), g, g.data))
                is Element -> out.addAll(childBoxes(g, parentStyle, container))   // the children of a display:contents box are boxes of its parent: a grid item stays one
                else -> {}
            }
            leaveCounters(c, saved)
            return out
        }
        if (c.namespace == Element.SVG_NS && !c.isHtmlSvgRoot()) return emptyList()
        // special elements
        when {
            c.isHtml("br") -> return listOf(BreakBox(cs, c))
            c.isHtml("wbr") -> return emptyList()
            c.isHtml("img") -> return listOf(replaced(c, cs, ReplacedKind.IMAGE, disp))
            c.isHtml("canvas") -> return listOf(replaced(c, cs, ReplacedKind.CANVAS, disp))
            c.isHtml("video") -> return listOf(replaced(c, cs, ReplacedKind.VIDEO, disp))
            c.isHtml("audio") -> return if (c.hasAttribute("controls")) listOf(replaced(c, cs, ReplacedKind.AUDIO, disp)) else emptyList()
            c.isHtml("iframe") || c.isHtml("frame") -> return listOf(replaced(c, cs, ReplacedKind.IFRAME, disp))
            c.isHtml("embed") || c.isHtml("object") && c.children.none { it is Element } -> return listOf(replaced(c, cs, ReplacedKind.OBJECT, disp))
            c.isHtml("textarea") -> return listOf(replaced(c, cs, ReplacedKind.TEXTAREA, disp))
            c.isHtml("select") -> return listOf(replaced(c, cs, ReplacedKind.SELECT, disp))
            c.isHtml("progress") -> return listOf(replaced(c, cs, ReplacedKind.PROGRESS, disp))
            c.isHtml("meter") -> return listOf(replaced(c, cs, ReplacedKind.METER, disp))
            c.isHtml("input") -> {
                val t = (c.getAttribute("type") ?: "text").lowercase()
                if (t == "hidden") return emptyList()
                return listOf(replaced(c, cs, ReplacedKind.INPUT, disp))
            }
            c.localName == "svg" && c.namespace == Element.SVG_NS -> return listOf(replaced(c, cs, ReplacedKind.SVG, disp))
        }
        val box = BlockBox(cs, c)
        boxOf[c] = box
        applyKind(box, disp, c)
        if (disp == "list-item") makeMarker(box, c, cs)
        when (box.kind) {
            Kind.TABLE -> buildTable(box, c, cs)
            else -> buildInto(box, c, cs)
        }
        if (isInlineDisplay(disp) && disp != "inline" && disp != "ruby") {
            // inline-block etc.: atomic inline
            finishBlock(box)
            return listOf(box)
        }
        if (disp == "inline" || disp == "ruby" || disp == "ruby-text") {
            // inline element: convert to InlineBox, hoisting block children
            return inlineWrap(box, c, cs)
        }
        finishBlock(box)
        return listOf(box)
    }

    private fun Element.isHtmlSvgRoot() = localName == "svg" && parent.let { it !is Element || it.namespace != Element.SVG_NS }

    private fun applyKind(box: BlockBox, disp: String, e: Element) {
        box.inlineLevel = isInlineDisplay(disp) && disp != "inline"
        box.kind = when (disp) {
            "flex", "inline-flex" -> Kind.FLEX
            "grid", "inline-grid" -> Kind.GRID
            "table", "inline-table" -> Kind.TABLE
            "table-row" -> Kind.TABLE_ROW
            "table-row-group", "table-header-group", "table-footer-group" -> Kind.TABLE_ROW_GROUP
            "table-cell" -> Kind.TABLE_CELL
            "table-caption" -> Kind.TABLE_CAPTION
            "table-column", "table-column-group" -> Kind.TABLE_COLUMN
            "flow-root" -> Kind.FLOW_ROOT
            else -> Kind.BLOCK
        }
        if (box.kind == Kind.TABLE_CELL) {
            box.colspan = (e.getAttribute("colspan")?.trim()?.toIntOrNull() ?: 1).coerceIn(1, 1000)
            box.rowspan = (e.getAttribute("rowspan")?.trim()?.toIntOrNull() ?: 1).coerceIn(0, 65534).let { if (it == 0) 1 else it }
        }
        // display:inline elements with float/abspos were blockified earlier
    }

    /** Turn an element built as BlockBox with inline display into InlineBox pieces. */
    private fun inlineWrap(tmp: BlockBox, e: Element, cs: ComputedStyle): List<Box> {
        val out = ArrayList<Box>()
        var cur = InlineBox(cs, e)
        cur.openEnd = false
        var started = false
        var sawBlock = false
        fun flush(last: Boolean) {
            if (cur.children.isNotEmpty() || !sawBlock) {
                cur.openEnd = !last
                out.add(cur)
            }
        }
        // children of tmp were assembled; if tmp.inlineContent they're all inline. If it's mixed, the assembler wrapped runs into anonymous blocks.
        for (ch in tmp.children) {
            val isBlockish = ch is BlockBox && !ch.inlineLevel && ch.parent != null
            val block = (ch is BlockBox && !ch.inlineLevel || ch is ReplacedBox && !ch.inlineLevel) && !ch.isOutOfFlow && !ch.isFloat
            if (block && !(ch is BlockBox && ch.anonymous && ch.inlineContent && false)) {
                if (ch is BlockBox && ch.anonymous && ch.inlineContent) {
                    // anonymous wrapper of inline run inside inline: unwrap back into inline content
                    for (g in ch.children) { g.parent = cur; cur.children.add(g) }
                    continue
                }
                flush(false)
                sawBlock = true
                out.add(ch)
                cur = InlineBox(cs, e); cur.openStart = true
            } else { ch.parent = cur; cur.children.add(ch) }
        }
        flush(true)
        for (b in out) if (b is InlineBox) { b.parent = null; if (b.openStart && out.indexOf(b) == 0) b.openStart = false }
        if (out.isNotEmpty() && out.first() is InlineBox) (out.first() as InlineBox).openStart = false
        boxOf[e] = out.firstOrNull { it is InlineBox } ?: tmp
        return out
    }

    private fun replaced(c: Element, cs: ComputedStyle, kind: ReplacedKind, disp: String): Box {
        val rb = ReplacedBox(cs, c, kind)
        rb.inlineLevel = isInlineDisplay(disp) || disp == "inline" || disp == "list-item" && false
        boxOf[c] = rb
        if (kind == ReplacedKind.IMAGE) {
            val choice = res.imageChoice(c, doc.url)
            rb.alt = c.getAttribute("alt")
            if (choice != null) {
                val abs = choice.url
                rb.imageUrl = abs
                rb.image = res.image(abs)
                // an image picked for a denser screen is that many times smaller on the page (`2x`, or `480w` for a slot narrower than 480 px)
                rb.intrinsicW = rb.image?.let { it.width / choice.density }; rb.intrinsicH = rb.image?.let { it.height / choice.density }
            }
            if (rb.image == null) {
                // broken image: if alt non-empty and no explicit dimensions, render as inline text
                val hasDims = cs.width !is Len.Auto || cs.height !is Len.Auto
                if (!hasDims && !rb.alt.isNullOrEmpty()) {
                    val inl = InlineBox(cs, c)
                    inl.add(TextBox(ComputedStyle.inheriting(cs, "inline"), null, rb.alt!!))
                    return inl
                }
                if (!hasDims && rb.alt != null) { rb.intrinsicW = 0.0; rb.intrinsicH = 0.0 }
            }
        }
        if (kind == ReplacedKind.CANVAS) { rb.intrinsicW = (c.getAttribute("width")?.toDoubleFast() ?: 300.0); rb.intrinsicH = (c.getAttribute("height")?.toDoubleFast() ?: 150.0) }
        if (kind == ReplacedKind.IFRAME) { rb.intrinsicW = 300.0; rb.intrinsicH = 150.0 }
        if (kind == ReplacedKind.VIDEO) {
            // the size of the picture once the player knows it (a poster-less video is 300 x 150 until then); width/height attributes win, a missing one follows the picture's ratio
            val vs = res.videoSize(c)
            val aw = c.getAttribute("width")?.toDoubleFast(); val ah = c.getAttribute("height")?.toDoubleFast()
            if (vs != null && vs.first > 0 && vs.second > 0) {
                rb.intrinsicW = aw ?: if (ah != null) ah * vs.first / vs.second else vs.first
                rb.intrinsicH = ah ?: if (aw != null) aw * vs.second / vs.first else vs.second
            } else { rb.intrinsicW = aw ?: 300.0; rb.intrinsicH = ah ?: 150.0 }
        }
        if (kind == ReplacedKind.SVG) {
            val vb = c.getAttribute("viewbox")?.trim()?.let { Scan.splitWsComma(it) }?.mapNotNull { it.toDoubleFast() }
            val w = c.getAttribute("width")?.let { Scan.leadingNumber(it)?.toDoubleFast() }
            val h = c.getAttribute("height")?.let { Scan.leadingNumber(it)?.toDoubleFast() }
            rb.intrinsicW = w ?: vb?.getOrNull(2)?.takeIf { h == null || true && vb.size == 4 && cs.width is Len.Auto }?.let { if (w == null && h != null && vb[3] != 0.0) h * vb[2] / vb[3] else it } ?: 300.0
            rb.intrinsicH = h ?: vb?.getOrNull(3)?.let { if (w != null && vb[2] != 0.0) w * vb[3] / vb[2] else it } ?: 150.0
            if (w == null && h == null && vb == null) { rb.intrinsicW = 300.0; rb.intrinsicH = 150.0 }
            rb.ratioOnly = w == null && h == null && vb != null && vb.size == 4 && vb[2] > 0.0 && vb[3] > 0.0
        }
        if (kind == ReplacedKind.IMAGE && rb.image == null && rb.intrinsicW == null) {
            // not loaded (yet): width/height attributes give its aspect ratio, as in browsers, so its box keeps its place when it arrives
            val aw = c.getAttribute("width")?.trim()?.toDoubleFast(); val ah = c.getAttribute("height")?.trim()?.toDoubleFast()
            if (aw != null && ah != null && aw > 0 && ah > 0 && rb.imageUrl != null) { rb.intrinsicW = aw; rb.intrinsicH = ah } else { rb.intrinsicW = 0.0; rb.intrinsicH = 0.0 }
            rb.imageUrl?.let { res.imageSizeGuessed(it, rb.intrinsicW!!, rb.intrinsicH!!) }
        }
        return rb
    }

    // ---- assemble children: group inline runs into anonymous blocks when mixed with blocks
    private fun assemble(container: BlockBox, items0: List<Box>, cs: ComputedStyle) {
        val items = items0
        if (container.kind == Kind.FLEX || container.kind == Kind.GRID) {
            // each in-flow child becomes a flex/grid item: blockify inline runs of text into anonymous blocks
            val run = ArrayList<Box>()
            fun flushRun() {
                if (run.isEmpty()) return
                if (run.all { it is TextBox && it.text.isBlank() }) { run.clear(); return }
                val anon = anonBlock(cs); for (r in run) anon.add(r); anon.inlineContent = true; container.add(anon); run.clear()
            }
            for (b in items) {
                if (b is TextBox || b is InlineBox && !hasOutOfFlowOnly(b) ) {
                    if (b is TextBox) run.add(b) else { flushRun(); run.add(b); }
                    if (b is InlineBox) flushRun()
                } else { flushRun(); addBlockChild(container, b) }
            }
            flushRun()
            return
        }
        val hasBlock = items.any { isBlockLevelBox(it) }
        if (!hasBlock) {
            for (b in items) container.add(b)
            container.inlineContent = true
            return
        }
        var run = ArrayList<Box>()
        fun flushRun() {
            if (run.isEmpty()) return
            if (run.all { it is TextBox && isCollapsibleWs(it.text, it.style.whiteSpace) }) { run = ArrayList(); return }
            val anon = anonBlock(cs); anon.inlineContent = true
            for (r in run) anon.add(r)
            container.add(anon); run = ArrayList()
        }
        for (b in items) {
            if (isBlockLevelBox(b)) { flushRun(); addBlockChild(container, b) } else run.add(b)
        }
        flushRun()
        container.inlineContent = false
    }
    private fun hasOutOfFlowOnly(b: InlineBox) = false
    private fun isCollapsibleWs(t: String, ws: String) = !TextUtil.preservesSpaces(ws) && t.all { it == ' ' || it == '\n' || it == '\t' || it == '\r' || it == '\u000c' }
    private fun isBlockLevelBox(b: Box) = ((b is BlockBox && !b.inlineLevel) || (b is ReplacedBox && !b.inlineLevel)) && !b.isOutOfFlow && !b.isFloat

    private fun addBlockChild(container: BlockBox, b: Box) {
        // out-of-flow boxes are registered with their containing block at layout time; keep them in tree for static position
        container.add(b)
    }

    private fun anonBlock(cs: ComputedStyle): BlockBox {
        val s = ComputedStyle.inheriting(cs, "block")
        return BlockBox(s, null).also { it.anonymous = true }
    }

    private fun finishBlock(b: BlockBox) {
        // table-internal fixups happen in buildTable
    }

    // ---- tables
    private fun buildTable(table: BlockBox, e: Element, cs: ComputedStyle) {
        // build children as usual then fix up anonymous wrappers
        val tmp = BlockBox(cs, e)
        buildInto(tmp, e, cs)
        val kids = tmp.children.toList()
        var rowGroupChildren = ArrayList<Box>()
        fun anonOf(kind: Kind, display: String): BlockBox { val s = ComputedStyle.inheriting(cs, display); val b = BlockBox(s, null, kind); b.anonymous = true; return b }
        fun wrapCells(cells: List<Box>): BlockBox {
            val row = anonOf(Kind.TABLE_ROW, "table-row")
            for (c in cells) row.add(c)
            return row
        }
        val out = ArrayList<Box>()
        var looseCells = ArrayList<Box>()
        fun flushLoose() { if (looseCells.isNotEmpty()) { out.add(wrapCells(looseCells)); looseCells = ArrayList() } }
        for (k in kids) {
            val kk = (k as? BlockBox)?.kind
            when (kk) {
                Kind.TABLE_CELL -> looseCells.add(k)
                Kind.TABLE_ROW, Kind.TABLE_ROW_GROUP, Kind.TABLE_CAPTION, Kind.TABLE_COLUMN -> { flushLoose(); out.add(k) }
                else -> {
                    if (k is TextBox && k.text.isBlank()) continue
                    // wrap in anonymous cell
                    val cell = anonOf(Kind.TABLE_CELL, "table-cell"); cell.inlineContent = k.isInlineLevel; cell.add(k)
                    if (k is BlockBox && !k.inlineLevel) cell.inlineContent = false
                    looseCells.add(cell)
                }
            }
        }
        flushLoose()
        // rows directly under table need a row group? Layout handles rows and groups uniformly.
        // fix rows inside groups: wrap loose cells
        for (g in out) if (g is BlockBox && g.kind == Kind.TABLE_ROW_GROUP) {
            val gk = g.children.toList(); g.children.clear()
            var loose = ArrayList<Box>()
            for (k in gk) {
                if ((k as? BlockBox)?.kind == Kind.TABLE_CELL) loose.add(k)
                else { if (loose.isNotEmpty()) { g.add(wrapCells(loose)); loose = ArrayList() }; if (!(k is TextBox && k.text.isBlank())) g.add(k) }
            }
            if (loose.isNotEmpty()) g.add(wrapCells(loose))
        }
        for (g in out) if (g is BlockBox && g.kind == Kind.TABLE_ROW) {
            // ensure only cells in rows
            val gk = g.children.toList(); g.children.clear()
            for (k in gk) if ((k as? BlockBox)?.kind == Kind.TABLE_CELL) g.add(k) else if (!(k is TextBox && k.text.isBlank())) { val cell = anonOf(Kind.TABLE_CELL, "table-cell"); cell.inlineContent = k.isInlineLevel; cell.add(k); g.add(cell) }
        }
        for (k in out) table.add(k)
        table.inlineContent = false
    }

    // ---- lists
    private fun makeMarker(box: BlockBox, e: Element, cs: ComputedStyle) {
        val ls = cs.listStyleType
        // counter handling for list-item
        val c = counters.getOrPut("list-item") { ArrayList() }
        var value: Int
        if (e.isHtml("li") && e.getAttribute("value")?.trim()?.toIntOrNull() != null) { value = e.getAttribute("value")!!.trim().toInt(); if (c.isEmpty()) c.add(Counter(value, e.parent)) else c.last().value = value }
        else {
            if (c.isEmpty()) c.add(Counter(0, e.parent))
            val step = if ((e.parent as? Element)?.isHtml("ol") == true && (e.parent as Element).hasAttribute("reversed")) -1 else 1
            c.last().value += step
            value = c.last().value
        }
        if (cs.listStyleImage != null && cs.listStyleImage!!.startsWith("url(")) {
            val u = UrlUtil.resolve(doc.url, StyleBuilder.unurl(cs.listStyleImage!!))
            val info = res.image(u)
            if (info != null) { box.marker = MarkerBox(ComputedStyle.inheriting(cs, "inline"), null, u, cs.listStylePosition == "inside", null); return }
        }
        val text = ListStyles.format(ls, value) ?: run { return }
        val bullet = if (ListStyles.isBullet(ls)) ListStyles.bulletChar(ls) else null
        val mtext = bullet ?: (text + ". ").let { if (ls in SET_BOXBUILDER_1) "$text. " else it }
        box.marker = MarkerBox(ComputedStyle.inheriting(cs, "inline"), mtext, null, cs.listStylePosition == "inside", bullet)
    }

    // ---- counters
    private fun enterCounters(e: Element, cs: ComputedStyle): List<Pair<String, Counter>> {
        val pushed = ArrayList<Pair<String, Counter>>()
        if (e.isHtml("ol", "ul", "menu")) {
            val start = (e.getAttribute("start")?.trim()?.toIntOrNull())
            val rev = e.isHtml("ol") && e.hasAttribute("reversed")
            val init = if (rev) (start ?: e.childElements.count { it.isHtml("li") }) + 1 else (start ?: 1) - 1
            val c = Counter(init, e); counters.getOrPut("list-item") { ArrayList() }.add(c); pushed.add("list-item" to c)
        }
        if (cs.counterReset != "none") {
            val t = TopLevel.splitSpace(cs.counterReset)
            var i = 0
            while (i < t.size) {
                val name = t[i]; var v = 0
                if (i + 1 < t.size && t[i + 1].toIntOrNull() != null) { v = t[i + 1].toInt(); i++ }
                val c = Counter(v, e); counters.getOrPut(name) { ArrayList() }.add(c); pushed.add(name to c); i++
            }
        }
        if (cs.counterIncrement != "none") {
            val t = TopLevel.splitSpace(cs.counterIncrement)
            var i = 0
            while (i < t.size) {
                val name = t[i]; var by = 1
                if (i + 1 < t.size && t[i + 1].toIntOrNull() != null) { by = t[i + 1].toInt(); i++ }
                val l = counters.getOrPut(name) { ArrayList() }
                if (l.isEmpty()) { val c = Counter(0, e.parent); l.add(c); pushed.add(name to c) }
                l.last().value += by; i++
            }
        }
        return pushed
    }
    private fun leaveCounters(e: Element, pushed: List<Pair<String, Counter>>) {
        for ((n, c) in pushed.reversed()) counters[n]?.remove(c)
    }

    // ---- generated content
    private fun pseudo(e: Element, cs: ComputedStyle, which: String): List<Box>? {
        val ps = engine.compute(e, cs, which) ?: return null
        val items = parseContent(ps.content ?: return null, e, ps)
        if (items.isEmpty()) return null
        val disp = ps.display
        if (disp == "none") return null
        val boxes = ArrayList<Box>()
        val textSb = StringBuilder()
        for (it in items) if (it is String) textSb.append(it)
        // Wrap in a block/inline box styled by pseudo style.
        val effective = effectiveDisplay(e, ps, cs).let { if (ps.float != "none" || ps.position == "absolute") blockify(it) else it }
        val inner: List<Box> = items.map { if (it is String) TextBox(ComputedStyle.inheriting(ps, "inline"), null, it) else ReplacedBox(ComputedStyle.inheriting(ps, "inline"), null, ReplacedKind.IMAGE).also { rb -> val url = it as ImageRef; rb.image = res.image(url.url); rb.intrinsicW = rb.image?.width ?: 0.0; rb.intrinsicH = rb.image?.height ?: 0.0 } }
        if (effective == "inline") {
            val ib = InlineBox(ps, null); for (b in inner) ib.add(b); boxes.add(ib)
        } else {
            val bb = BlockBox(ps, null); bb.anonymous = false
            applyKind(bb, effective, e)
            for (b in inner) bb.add(b); bb.inlineContent = true
            boxes.add(bb)
        }
        return boxes
    }

    private class ImageRef(val url: String)

    private fun parseContent(raw: String, e: Element, ps: ComputedStyle): List<Any> {
        val out = ArrayList<Any>()
        val toks = TopLevel.splitSpace(raw)
        for (t in toks) {
            val l = t.lowercase()
            when {
                t.startsWith("\"") || t.startsWith("'") -> out.add(unescape(t.substring(1, t.length - 1)))
                l.startsWith("attr(") -> out.add(e.getAttribute(t.substring(5, t.length - 1).trim().lowercase()) ?: "")
                l.startsWith("counter(") -> { val a = TopLevel.splitComma(t.substring(8, t.length - 1)); out.add(counterText(a[0].trim(), a.getOrNull(1)?.trim() ?: "decimal")) }
                l.startsWith("counters(") -> {
                    val a = TopLevel.splitComma(t.substring(9, t.length - 1))
                    val sep = a.getOrNull(1)?.trim()?.trim('"', '\'') ?: "."
                    out.add((counters[a[0].trim()] ?: ArrayList()).joinToString(sep) { ListStyles.format(a.getOrNull(2)?.trim() ?: "decimal", it.value) ?: "" })
                }
                l == "open-quote" -> { out.add(if (quoteDepth % 2 == 0) "“" else "‘"); quoteDepth++ }
                l == "close-quote" -> { if (quoteDepth > 0) quoteDepth--; out.add(if (quoteDepth % 2 == 0) "”" else "’") }
                l == "no-open-quote" -> quoteDepth++
                l == "no-close-quote" -> if (quoteDepth > 0) quoteDepth--
                l.startsWith("url(") -> out.add(ImageRef(UrlUtil.resolve(doc.url, StyleBuilder.unurl(t))))
            }
        }
        return out
    }
    private fun counterText(name: String, style: String): String {
        val l = counters[name]
        return ListStyles.format(style, l?.lastOrNull()?.value ?: 0) ?: ""
    }
    private fun unescape(s: String): String {
        if (!s.contains('\\')) return s
        val sb = StringBuilder(); var i = 0
        while (i < s.length) {
            if (s[i] == '\\' && i + 1 < s.length) {
                var j = i + 1
                while (j < s.length && j < i + 7 && (s[j].isDigit() || s[j].lowercaseChar() in 'a'..'f')) j++
                if (j > i + 1) { sb.appendCodePoint(s.substring(i + 1, j).toInt(16)); if (j < s.length && s[j] == ' ') j++; i = j } else { sb.append(s[i + 1]); i += 2 }
            } else { sb.append(s[i]); i++ }
        }
        return sb.toString()
    }
}

object UrlUtil {
    fun resolve(base: String, ref: String): String {
        if (ref.startsWith("data:") || ref.startsWith("blob:") || ref.startsWith("javascript:") || ref.startsWith("about:")) return ref
        return try {
            if (base == "about:blank" || base.isEmpty()) java.net.URI(ref).toString()
            else {
                val b = java.net.URI(base.substringBefore('#'))
                val fixed = if (b.host != null && b.rawPath.isNullOrEmpty()) java.net.URI(b.scheme + "://" + b.rawAuthority + "/" + (b.rawQuery?.let { "?$it" } ?: "")) else b
                val r = encode(ref.trim())
                when {   // java.net.URI follows RFC 2396 here: "?q" would drop the base's last path segment
                    r.isEmpty() -> fixed.toString()
                    r.startsWith("?") -> fixed.toString().substringBefore('?') + r
                    r.startsWith("#") -> fixed.toString() + r
                    else -> dotSegments(fixed.resolve(java.net.URI(r)))
                }
            }
        } catch (e: Exception) { ref }
    }
    /** The URL as a string with `.` and `..` path segments removed: java.net.URI does that for relative references only, browsers for every URL (`https://h/a/../../b` is `https://h/b`; no going above the root). */
    fun dotSegments(u: java.net.URI): String {
        val path = u.rawPath
        if (u.host == null || path == null || !(path.contains("/./") || path.contains("/../") || path.endsWith("/.") || path.endsWith("/.."))) return u.toString()
        val n = u.normalize()
        return buildString {
            append(n.scheme).append("://").append(n.rawAuthority)
            append(n.rawPath.replace(Regex("^(/\\.\\.)+(?=/|$)"), "").ifEmpty { "/" })
            n.rawQuery?.let { append('?').append(it) }; n.rawFragment?.let { append('#').append(it) }
        }
    }

    /**
     * Percent-encodes what java.net.URI refuses but browsers accept in a URL: spaces, quotes, `<>\^`{|}`, non-ASCII, and `[` `]` outside the host
     * (Next.js routes like `/[[...slug]]?x=1`; `[::1]` hosts stay). Public: `new URL()` parses with it too.
     */
    fun encode(s: String): String {
        val a0 = if (s.startsWith("//")) 2 else s.indexOf("://").let { i -> if (i > 0 && s.substring(0, i).all { it.isLetterOrDigit() || it == '+' || it == '-' || it == '.' }) i + 3 else -1 }
        val a1 = if (a0 < 0) -1 else (a0 until s.length).firstOrNull { s[it] == '/' || s[it] == '?' || s[it] == '#' } ?: s.length
        val sb = StringBuilder()
        for ((i, c) in s.withIndex()) {
            val bracket = (c == '[' || c == ']') && !(i in a0 until a1)
            if (!bracket && c.code < 128 && c != ' ' && c != '"' && c != '<' && c != '>' && c != '\\' && c != '^' && c != '`' && c != '{' && c != '|' && c != '}') sb.append(c)
            else for (b in c.toString().toByteArray()) sb.append('%').append("%02X".format(b.toInt() and 0xFF))
        }
        return sb.toString()
    }
}

// sets the hot paths test against, built once
private val SET_BOXBUILDER_1 = setOf("lower-greek", "arabic-indic", "devanagari", "bengali", "thai")
