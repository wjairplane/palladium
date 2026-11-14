package app.palladium.engine

import app.palladium.engine.layout.*
import kotlin.test.*

/** The block-layout memo (boxes laid out again with the same inputs keep their layout) changes no geometry. */
class LayoutMemoTest {
    private fun geometry(t: RenderTree): List<String> {
        val out = ArrayList<String>()
        fun walk(b: Box) { out.add("${b.javaClass.simpleName} ${b.x} ${b.y} ${b.w} ${b.h}" + (if (b is BlockBox) " ${b.scrollW} ${b.scrollH} ${b.lines.size}" else "")); for (c in b.children) walk(c) }
        t.root?.let { walk(it) }
        return out
    }

    private fun nested(depth: Int): String = if (depth == 0) "<p>Some text that wraps over a few lines in a narrow box <b>bold</b> and <a href=#>a link</a>.</p><img width=30 height=20>"
        else "<div style='display:flex;gap:4px;padding:3px'><div style='flex:1 1 40px'>${nested(depth - 1)}</div><div style='flex:2'>${nested(depth - 1)}<span style='display:inline-block;width:20px'>x</span></div></div>"

    private fun check(html: String, expectSkips: Boolean) {
        val was = LayoutEngine.memoEnabled
        try {
            LayoutEngine.memoEnabled = false
            val a = Pipeline.layoutHtml(html, 360.0, 640.0)
            LayoutEngine.memoEnabled = true
            val b = Pipeline.layoutHtml(html, 360.0, 640.0)
            assertEquals(geometry(a), geometry(b))
            if (expectSkips) assertTrue(b.layout.nMemoSkipped > 0, "the memo never hit")
            assertEquals(0L, a.layout.nMemoSkipped)
        } finally { LayoutEngine.memoEnabled = was }
    }

    @Test fun nestedFlexLayoutsAreTheSame() = check("<body style='margin:0'>${nested(4)}", true)
    @Test fun flexWithStretchAndWrap() = check("<body style='margin:0'><div style='display:flex;flex-wrap:wrap;align-items:stretch;width:300px'>" + (1..9).joinToString("") { "<div style='flex:1 0 ${60 + it * 5}px;border:1px solid'><div style='display:flex'>${nested(1)}</div></div>" } + "</div>", false)
    @Test fun absoluteAndFloatsInsideItems() = check("<body style='margin:0'><div style='display:flex;position:relative'><div style='flex:1'><div style='position:absolute;right:0;top:0;width:10px;height:10px'></div><p>text</p></div><div style='flex:1'><div style='float:left;width:20px;height:20px'></div>${nested(2)}</div></div>", false)
    @Test fun gridTablesAndInlineBlocks() = check("<body style='margin:0'><div style='display:grid;grid-template-columns:1fr 2fr'><div>${nested(2)}</div><table><tr><td>${nested(2)}</td><td>cell</td></tr></table></div><span style='display:inline-block;width:80px'>${nested(1)}</span>", false)

    private fun nestedGrid(depth: Int): String = if (depth == 0) "<p>Some text that wraps over a few lines in a narrow box.</p>"
        else "<div style='display:grid;grid-template-columns:1fr 1fr;gap:4px'><div style='padding:2px'>${nestedGrid(depth - 1)}</div><div style='padding:2px'>short</div></div>"
    private fun count(html: String, memo: Boolean): Pair<Long, Int> {
        val was = LayoutEngine.memoEnabled
        try {
            LayoutEngine.memoEnabled = memo
            val t = Pipeline.layoutHtml(html, 360.0, 640.0)
            var boxes = 0; fun walk(b: Box) { if (b is BlockBox) boxes++; b.children.forEach { walk(it) } }; t.root?.let { walk(it) }
            return t.layout.nBlocks to boxes
        } finally { LayoutEngine.memoEnabled = was }
    }

    /** Grid items are laid out at their column width for the row's height and again with that height as their own; with a block item inside a grid inside a grid, that was 2 to the power of the depth. */
    @Test fun nestedGridsAreLaidOutAboutOncePerBox() {
        val html = "<body style='margin:0'>${nestedGrid(7)}"
        check(html, true)
        val (on, boxes) = count(html, true)
        assertTrue(on <= boxes * 3, "$on block layouts for $boxes boxes")
        val (off, _) = count(html, false)
        assertTrue(off > on * 3, "the memo should save most of the $off layouts (it made $on)")
    }

    /** Boxes with absolutely positioned descendants placed against a far ancestor are skipped too: the descendants register again with their containing block. */
    @Test fun boxesWithAbsoluteDescendantsOfAnOuterContainingBlockAreSkipped() {
        val html = "<body style='margin:0'><div style='position:relative;display:grid;grid-template-columns:1fr 1fr'><div>${nested(2)}<span style='position:absolute;right:3px;bottom:4px;width:10px;height:10px'></span></div>" +
            "<div style='display:flex'><div style='flex:1'><div style='position:absolute;left:5px;top:6px;width:7px;height:8px'></div>${nested(2)}</div></div></div>"
        check(html, true)
    }

    /** A collapsed-border table laid out again (it is, as a grid item: for the row's height, then again) must give what it gave the first time: its cells' borders were read back from the last layout. */
    @Test fun aCollapsedBorderTableLaidOutAgainKeepsItsGeometry() {
        val table = "<table style='border-collapse:collapse;border:3px solid'><tr><td style='border:2px solid;padding:3px'>some text in a cell</td><td style='border:1px solid;padding:3px'>b</td></tr><tr><td style='border:1px solid'>c</td><td style='border:4px solid'>d</td></tr></table>"
        fun tableGeometry(t: RenderTree): List<String> { val out = ArrayList<String>(); fun walk(b: Box, inTable: Boolean) { val here = inTable || (b is BlockBox && b.kind == Kind.TABLE); if (here) out.add("${b.w} ${b.h}"); b.children.forEach { walk(it, here) } }; t.root?.let { walk(it, false) }; return out }
        // the same table at the same width: once in a block, and as a grid item (laid out for the row's height and again)
        val once = tableGeometry(Pipeline.layoutHtml("<body style='margin:0'><div style='width:300px'>$table</div>", 360.0, 640.0))
        val html = "<body style='margin:0'><div style='display:grid;grid-template-columns:300px 1fr'><div>$table</div><div style='height:200px'>x</div></div>"
        assertTrue(once.size > 5)
        val was = LayoutEngine.memoEnabled
        try { for (memo in listOf(false, true)) { LayoutEngine.memoEnabled = memo; assertEquals(once, tableGeometry(Pipeline.layoutHtml(html, 360.0, 640.0)), "memo $memo") } } finally { LayoutEngine.memoEnabled = was }
    }
}
