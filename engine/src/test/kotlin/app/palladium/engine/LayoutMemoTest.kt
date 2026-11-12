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
}
