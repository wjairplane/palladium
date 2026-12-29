package app.palladium.engine

import app.palladium.engine.layout.*
import kotlin.test.*

class GridTest {
    private fun lay(html: String, vw: Double = 800.0) = Pipeline.layoutHtml("<!doctype html><style>body{margin:0}</style>$html", vw)
    private fun RenderTree.box(id: String) = boxes[doc.getElementById(id)!!] as Box
    private fun Box.absX(): Double { var x = 0.0; var b: Box? = this; while (b != null) { x += b.x; b.parent?.let { x += it.childOffsetX }; b = b.parent }; return x }
    private fun Box.absY(): Double { var y = 0.0; var b: Box? = this; while (b != null) { y += b.y; b.parent?.let { y += it.childOffsetY }; b = b.parent }; return y }

    @Test fun fixedColumns() {
        val t = lay("<div style='display:grid;grid-template-columns:100px 200px'><div id=a style='height:10px'></div><div id=b style='height:10px'></div><div id=c style='height:20px'></div></div>")
        assertEquals(100.0, t.box("a").w, 0.01); assertEquals(100.0, t.box("b").absX(), 0.01); assertEquals(200.0, t.box("b").w, 0.01)
        assertEquals(10.0, t.box("c").absY(), 0.01); assertEquals(0.0, t.box("c").absX(), 0.01)
    }
    @Test fun frUnits() {
        val t = lay("<div style='display:grid;grid-template-columns:1fr 2fr;width:600px'><div id=a style='height:10px'></div><div id=b style='height:10px'></div></div>")
        assertEquals(200.0, t.box("a").w, 0.01); assertEquals(400.0, t.box("b").w, 0.01)
    }
    @Test fun gap() {
        val t = lay("<div style='display:grid;grid-template-columns:100px 100px;gap:10px 20px'><div id=a style='height:10px'></div><div id=b style='height:10px'></div><div id=c style='height:10px'></div></div>")
        assertEquals(120.0, t.box("b").absX(), 0.01); assertEquals(20.0, t.box("c").absY(), 0.01)
    }
    @Test fun repeatAutoFill() {
        val t = lay("<div style='display:grid;grid-template-columns:repeat(auto-fill,100px);width:350px'><div id=a style='height:1px'></div><div id=b style='height:1px'></div><div id=c style='height:1px'></div><div id=d style='height:1px'></div></div>")
        assertEquals(0.0, t.box("d").absX(), 0.01); assertEquals(1.0, t.box("d").absY(), 0.01)
    }
    @Test fun spanAndExplicitPlacement() {
        val t = lay("<div style='display:grid;grid-template-columns:100px 100px 100px'><div id=a style='grid-column:1 / span 2;height:10px'></div><div id=b style='grid-column:3;grid-row:1;height:10px'></div></div>")
        assertEquals(200.0, t.box("a").w, 0.01); assertEquals(200.0, t.box("b").absX(), 0.01); assertEquals(0.0, t.box("b").absY(), 0.01)
    }
    @Test fun templateAreas() {
        val t = lay("<div style='display:grid;grid-template-columns:100px 1fr;grid-template-rows:20px 30px;grid-template-areas:\"head head\" \"nav main\";width:500px'><div id=h style='grid-area:head'></div><div id=n style='grid-area:nav'></div><div id=m style='grid-area:main'></div></div>")
        assertEquals(500.0, t.box("h").w, 0.01); assertEquals(20.0, t.box("n").absY(), 0.01); assertEquals(100.0, t.box("m").absX(), 0.01); assertEquals(400.0, t.box("m").w, 0.01)
    }
    @Test fun autoRowsGrowToContent() {
        val t = lay("<div id=g style='display:grid;grid-template-columns:100px'><div style='height:40px'></div><div id=b style='height:10px'></div></div>")
        assertEquals(40.0, t.box("b").absY(), 0.01); assertEquals(50.0, t.box("g").h, 0.01)
    }
    @Test fun minmaxAutoFit() {
        val t = lay("<div style='display:grid;grid-template-columns:repeat(auto-fit,minmax(100px,1fr));width:450px'><div id=a style='height:1px'></div><div id=b style='height:1px'></div></div>")
        assertTrue(t.box("a").w >= 100.0)
    }
    @Test fun alignAndJustify() {
        val t = lay("<div style='display:grid;grid-template-columns:200px;grid-template-rows:100px;align-items:center;justify-items:center'><div id=a style='width:50px;height:20px'></div></div>")
        assertEquals(75.0, t.box("a").absX(), 0.01); assertEquals(40.0, t.box("a").absY(), 0.01)
    }

    @Test fun nestedGridsWithSpanningItemsStayInsideTheViewport() {
        val html = """
            <style>
              section { display:grid; justify-items:center }
              #outer { display:grid; width:100%; max-width:calc(100% - 32px); margin:0 16px;
                       grid-template-columns:repeat(12, 1fr); column-gap:8px }
              #lead { display:grid; width:100%; max-width:calc(100% - 32px); min-width:fit-content;
                      grid-template-columns:repeat(12, 1fr); column-gap:16px }
              .full { grid-column:1 / -1 }
              #image { display:block; width:100%; height:20px }
              #media { margin:0 -16px }
              #headline, #secondary { margin:0; font:20px/24px monospace }
              @media (min-width:600px) {
                #outer, #lead { grid-template-columns:repeat(24, 1fr); column-gap:16px }
                #headline { grid-column:1 / span 8 }
                #media { grid-column:9 / -1; margin:0 }
              }
            </style>
            <section><div id=outer>
              <article class=full><div id=lead>
                <div id=media class=full><img id=image alt=""></div>
                <h2 id=headline class=full>Morning headlines are available from the newsroom every morning</h2>
              </div></article>
              <h2 id=secondary class=full>Developments follow the evening announcement</h2>
            </div></section>
        """.trimIndent()
        for (width in listOf(360.0, 410.0, 768.0)) {
            val tree = lay(html, width)
            for (id in listOf("outer", "lead")) {
                assertEquals(16.0, tree.box(id).absX(), 0.01, "$id at viewport $width")
                assertEquals(width - 32.0, tree.box(id).w, 0.01, "$id at viewport $width")
            }
            val media = tree.box("image")
            assertEquals(if (width < 600.0) width else 16 * (width - 32.0 + 16) / 24 - 16, media.w, 0.01)
            assertTrue(media.absX() + media.w <= width + 0.01, "image at viewport $width")
            val headline = tree.box("headline") as BlockBox
            assertTrue(headline.lines.size > 1, "headline at viewport $width")
            assertTrue(headline.absX() + headline.w <= width - 16.0 + 0.01)
        }
    }

    @Test fun intrinsicGridUsesTrackPlacementAndCountsEachGapOnce() {
        val tree = lay("""
            <div id=grid style="display:grid; width:min-content; grid-template-columns:40px 50px;
                                grid-auto-columns:30px; column-gap:calc(10% + 5px)">
              <div style="grid-column:1 / 3; width:80px"></div>
              <div style="grid-column:3; width:20px"></div>
            </div>
        """.trimIndent())
        assertEquals(130.0, tree.box("grid").w, 0.01)
    }
}
