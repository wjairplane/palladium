package app.palladium.engine

import app.palladium.engine.layout.*
import kotlin.test.*

class TableTest {
    private fun lay(html: String, vw: Double = 800.0) = Pipeline.layoutHtml("<!doctype html><style>body{margin:0} table{border-spacing:0} td{padding:0}</style>$html", vw)
    private fun RenderTree.box(id: String) = boxes[doc.getElementById(id)!!] as Box
    private fun Box.absX(): Double { var x = 0.0; var b: Box? = this; while (b != null) { x += b.x; b.parent?.let { x += it.childOffsetX }; b = b.parent }; return x }
    private fun Box.absY(): Double { var y = 0.0; var b: Box? = this; while (b != null) { y += b.y; b.parent?.let { y += it.childOffsetY }; b = b.parent }; return y }

    @Test fun nestedTablesLayEachCellOutOnce() {
        // each level used to lay its cells out twice (once for the row height, once at it), so 12 levels made 2^12 layouts
        val depth = 12
        val t = lay("<table><tr><td>".repeat(depth) + "<span id=x>deep</span>" + "</td></tr></table>".repeat(depth) + "<table><tr><td id=a style='height:60px'>x</td><td id=b style='vertical-align:middle'>y</td></tr></table>")
        assertTrue(t.layout.nBlocks < 100, "block layouts: ${t.layout.nBlocks}")
        val b = t.box("b") as BlockBox
        assertEquals(60.0, b.h, 0.01); assertEquals((60 - 19.2) / 2, b.pt, 0.01, "middle: half the free height above the line")
        assertEquals(b.pt + b.lines[0].y + b.lines[0].baseline, b.baselineOffset!!, 0.01, "the baseline moves with the content")
    }
    @Test fun simpleTable() {
        val t = lay("<table id=t><tr><td id=a style='width:100px;height:20px'></td><td id=b style='width:50px'></td></tr><tr><td id=c style='height:30px'></td></tr></table>")
        assertEquals(100.0, t.box("a").w, 0.01); assertEquals(50.0, t.box("b").w, 0.01)
        assertEquals(100.0, t.box("b").absX(), 0.01)
        assertEquals(20.0, t.box("c").absY(), 0.01)
        assertEquals(50.0, t.box("t").h, 0.01)
        assertEquals(150.0, t.box("t").w, 0.01)
    }
    @Test fun autoWidthFromText() {
        val t = lay("<table><tr><td id=a>aaaa</td><td id=b>bb</td></tr></table>")
        assertEquals(32.0, t.box("a").w, 0.01); assertEquals(16.0, t.box("b").w, 0.01)
    }
    @Test fun fillsSpecifiedWidth() {
        val t = lay("<table id=t style='width:400px'><tr><td id=a>x</td><td id=b>y</td></tr></table>")
        assertEquals(400.0, t.box("t").w, 0.01)
        assertEquals(400.0, t.box("a").w + t.box("b").w, 0.01)
    }
    @Test fun colspan() {
        val t = lay("<table><tr><td id=a colspan=2 style='width:200px'></td></tr><tr><td id=b style='width:50px'></td><td id=c style='width:50px'></td></tr></table>")
        assertEquals(200.0, t.box("a").w, 0.01)
        assertEquals(100.0, t.box("b").w, 0.01)
    }
    @Test fun verticalAlignMiddle() {
        val t = lay("<table><tr><td style='height:100px'></td><td id=b style='vertical-align:middle'>x</td></tr></table>")
        val b = t.box("b")
        assertEquals(100.0, b.h, 0.01)
        assertTrue((b as BlockBox).lines.isNotEmpty())
    }
    @Test fun spacingAndBorders() {
        val t = lay("<table id=t style='border-spacing:5px'><tr><td id=a style='width:10px;height:10px'></td></tr></table>")
        assertEquals(20.0, t.box("t").w, 0.01); assertEquals(20.0, t.box("t").h, 0.01)
        assertEquals(5.0, t.box("a").absX(), 0.01)
    }
    @Test fun collapsedBordersDontCrash() {
        lay("<table style='border-collapse:collapse;border:2px solid'><tr><td style='border:1px solid'>a<td style='border:3px solid'>b</table>")
    }
    @Test fun nestedTableAndCaption() {
        val t = lay("<table><caption>cap</caption><tr><td><table id=n><tr><td>z</td></tr></table></td></tr></table>")
        assertNotNull(t.box("n"))
    }
}
