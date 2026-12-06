package app.palladium.engine

import app.palladium.engine.dom.*
import app.palladium.engine.layout.*
import kotlin.test.*

class LayoutTest {
    private fun lay(html: String, vw: Double = 800.0) = Pipeline.layoutHtml("<!doctype html><style>body{margin:0}</style>$html", vw)
    private fun RenderTree.box(id: String) = boxes[doc.getElementById(id)!!] as BlockBox
    private fun Box.absX(): Double { var x = 0.0; var b: Box? = this; while (b != null) { x += b.x; b.parent?.let { x += it.childOffsetX }; b = b.parent }; return x }
    private fun Box.absY(): Double { var y = 0.0; var b: Box? = this; while (b != null) { y += b.y; b.parent?.let { y += it.childOffsetY }; b = b.parent }; return y }

    @Test fun blockFillsWidth() {
        val t = lay("<div id=a style='height:50px'></div>")
        val a = t.box("a"); assertEquals(800.0, a.w); assertEquals(50.0, a.h); assertEquals(0.0, a.absY())
    }
    @Test fun marginsAndPaddingAndBorder() {
        val t = lay("<div id=a style='margin:10px 20px;padding:5px;border:2px solid;height:30px'></div>")
        val a = t.box("a")
        assertEquals(800.0 - 40, a.w); assertEquals(30.0 + 14, a.h); assertEquals(20.0, a.absX()); assertEquals(10.0, a.absY())
    }
    @Test fun siblingMarginsCollapse() {
        val t = lay("<div id=a style='height:10px;margin-bottom:20px'></div><div id=b style='height:10px;margin-top:30px'></div>")
        assertEquals(10.0 + 30.0, t.box("b").absY())
    }
    @Test fun negativeMarginCollapse() {
        val t = lay("<div id=a style='height:10px;margin-bottom:20px'></div><div id=b style='height:10px;margin-top:-5px'></div>")
        assertEquals(10.0 + 15.0, t.box("b").absY())
    }
    @Test fun parentChildMarginCollapse() {
        val t = lay("<div id=p><div id=c style='margin-top:25px;height:10px'></div></div><div id=n style='height:5px'></div>")
        assertEquals(25.0, t.box("p").absY()); assertEquals(25.0, t.box("c").absY())
        assertEquals(35.0, t.box("n").absY())
    }
    @Test fun paddingPreventsCollapse() {
        val t = lay("<div id=p style='padding-top:1px'><div id=c style='margin-top:25px;height:10px'></div></div>")
        assertEquals(0.0, t.box("p").absY()); assertEquals(26.0, t.box("c").absY())
    }
    @Test fun emptyBlockCollapsesThrough() {
        val t = lay("<div style='height:10px'></div><div id=e style='margin:20px 0'></div><div id=n style='height:10px;margin-top:30px'></div>")
        assertEquals(10.0 + 30.0, t.box("n").absY())
    }
    @Test fun autoMarginsCenter() {
        val t = lay("<div id=a style='width:200px;margin:0 auto;height:1px'></div>")
        assertEquals(300.0, t.box("a").absX())
    }
    @Test fun percentWidthAndBorderBox() {
        val t = lay("<div id=a style='width:50%;box-sizing:border-box;padding:10px;height:1px'></div>")
        assertEquals(400.0, t.box("a").w)
    }
    @Test fun textWraps() {
        // fixed metrics: 16px font => 8px per char; width 80px => 10 chars per line
        val t = lay("<p id=a style='margin:0;width:80px'>aaaa bbbb cccc dddd</p>")
        val a = t.box("a")
        assertEquals(2, a.lines.size)
        assertEquals(2 * 19.2, a.h, 0.5)
    }
    @Test fun lineHeightControlsHeight() {
        val t = lay("<p id=a style='margin:0;line-height:30px'>one<br>two<br>three</p>")
        assertEquals(90.0, t.box("a").h, 0.01)
    }
    @Test fun inlineBlockSizes() {
        val t = lay("<div id=a style='width:300px'><span id=s style='display:inline-block;width:100px;height:40px'></span></div>")
        val s = t.box("s"); assertEquals(100.0, s.w); assertEquals(40.0, s.h)
        assertTrue(t.box("a").h >= 40.0)
    }
    @Test fun floatsNextToText() {
        val t = lay("<div id=a style='width:200px'><div id=f style='float:left;width:50px;height:50px'></div><p id=p style='margin:0'>aaaa bbbb cccc dddd eeee</p></div>")
        val f = t.box("f"); assertEquals(0.0, f.absX()); assertEquals(0.0, f.absY())
        val p = t.box("p")
        // first lines are narrowed by the float: available width 150px = 18 chars
        assertTrue(p.lines.first().x >= 50.0 - 0.01, "line starts after float: ${p.lines.first().x}")
    }
    @Test fun floatRight() {
        val t = lay("<div id=f style='float:right;width:100px;height:10px'></div>")
        assertEquals(700.0, t.box("f").absX())
    }
    @Test fun clearBelowFloat() {
        val t = lay("<div style='float:left;width:50px;height:50px'></div><div id=c style='clear:both;height:5px'></div>")
        assertEquals(50.0, t.box("c").absY())
    }
    @Test fun overflowHiddenContainsFloat() {
        val t = lay("<div id=a style='overflow:hidden'><div style='float:left;width:50px;height:70px'></div></div>")
        assertEquals(70.0, t.box("a").h)
    }
    @Test fun absolutePositioning() {
        val t = lay("<div id=p style='position:relative;margin:50px;height:100px'><div id=a style='position:absolute;top:10px;left:20px;width:30px;height:40px'></div></div>")
        val a = t.box("a"); assertEquals(70.0, a.absX()); assertEquals(60.0, a.absY()); assertEquals(30.0, a.w)
    }
    @Test fun absoluteRightBottom() {
        val t = lay("<div id=p style='position:relative;width:200px;height:100px'><div id=a style='position:absolute;right:0;bottom:0;width:30px;height:40px'></div></div>")
        val a = t.box("a"); assertEquals(170.0, a.absX()); assertEquals(60.0, a.absY())
    }
    @Test fun fixedPositioning() {
        val t = lay("<div style='height:2000px'></div><div id=a style='position:fixed;top:5px;left:7px;width:10px;height:10px'></div>")
        val a = t.box("a"); assertEquals(7.0, a.absX()); assertEquals(5.0, a.absY())
    }
    @Test fun relativeOffset() {
        val t = lay("<div id=a style='position:relative;left:10px;top:5px;height:10px'></div>")
        assertEquals(10.0, t.box("a").relX); assertEquals(5.0, t.box("a").relY)
    }
    @Test fun relativeOffsetOfAnImageInAClippingBoxIsInPercentOfTheBox() {
        // reCAPTCHA's challenge tiles: one big image per tile, shifted by percentages of the tile and clipped by it
        val t = lay("<div style='width:95px;height:95px;overflow:hidden;position:relative'><img id=i width=380 height=380 style='position:relative;top:-100%;left:-200%'></div>")
        val i = t.boxes[t.doc.getElementById("i")!!] as ReplacedBox; assertEquals(-190.0, i.relX); assertEquals(-95.0, i.relY)
        assertEquals(380.0, i.w)
    }
    @Test fun listItemMarker() {
        val t = lay("<ul style='margin:0'><li id=l>x</li></ul>")
        assertNotNull(t.box("l").marker)
    }
    @Test fun headingDefaults() {
        val t = lay("<h1 id=h style='margin:0'>Title</h1>")
        assertEquals(32.0 * 1.2, t.box("h").h, 0.5)
    }
    @Test fun brokenHtmlDoesNotCrash() {
        val r = java.util.Random(3)
        val frags = listOf("<div>", "</div>", "<p>", "<span>", "text ", "<br>", "<table>", "<tr>", "<td>", "<ul>", "<li>", "<img>", "<b>", "</b>", "<div style='float:left;width:30px'>", "<div style='position:absolute'>", "<a href=x>", "<input>", "<button>", "<h1>", "long long long words here ", "<div style='display:flex'>", "<div style='display:grid'>", "<div style='display:inline-block'>")
        repeat(300) { val sb = StringBuilder(); repeat(r.nextInt(40)) { sb.append(frags[r.nextInt(frags.size)]) }; lay(sb.toString()) }
    }

    @Test fun percentMaxWidthImageDoesNotCollapseInShrinkToFitTable() {
        val res = object : Resources { override fun image(url: String) = ImageInfo(250.0, 163.0, null) }
        val doc = app.palladium.engine.html.Html.parse("<!doctype html><style>body{margin:0}</style><figure id=f style='display:table;margin:0'><img id=i src='a.png' style='max-width:100%;height:auto'></figure>")
        val t = Pipeline.layout(doc, 800.0, 600.0, FixedMeasurer, res)
        val img = t.boxes[doc.getElementById("i")!!]!!
        assertEquals(250.0, img.w, 0.01)
        assertTrue(t.box("f").w >= 250.0, "figure ${t.box("f").w}")
    }

    @Test fun absoluteInputWithExplicitWidthStillGetsAHeight() {
        val t = lay("<form style='position:relative;height:40px'><input id=b type=submit value='' style='position:absolute;top:0;bottom:0;margin:auto;width:18px;min-height:30px'></form>")
        val b = t.boxes[t.doc.getElementById("b")!!]!!
        assertTrue(b.h >= 30.0, "button height ${b.h}")
        assertEquals((40.0 - b.h) / 2, b.absY(), 0.01)
    }
}
