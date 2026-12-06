package app.palladium.engine

import app.palladium.engine.layout.*
import kotlin.test.*

/**
 * An inline `<svg viewBox="0 0 184 25">` with no width, height or CSS size has an aspect ratio and no size: in normal flow it is as wide as its
 * containing block (CSS 2.1 10.3.2), as in Chromium. NYT's masthead logo is one inside a 485 px link, and drew 184 px wide.
 * (Numbers checked against Chromium 1385 px wide, see NOTES-nyt.md.)
 */
class SvgViewBoxSizeTest {
    private fun lay(html: String) = Pipeline.layoutHtml("<!doctype html><style>body{margin:0}.box{width:500px}</style>$html", 1385.0)
    private fun RenderTree.svg(id: String) = boxes[doc.getElementById(id)!!] as ReplacedBox
    private val svg = "<svg id=s viewBox=\"0 0 184 25\"><rect width=184 height=25 /></svg>"

    @Test fun fillsItsBlockContainerKeepingTheRatio() {
        val s = lay("<div class=box>$svg</div>").svg("s")
        assertEquals(500.0, s.w, 0.01); assertEquals(500.0 * 25 / 184, s.h, 0.01)
    }

    @Test fun insideALinkWithAWidthAndMargins() {
        val t = lay("<a style='display:block;width:485px;margin:10px auto 6px' href=#>$svg</a>")
        assertEquals(485.0, t.svg("s").w, 0.01); assertEquals(485.0 * 25 / 184, t.svg("s").h, 0.01)
    }

    @Test fun marginsAndSquareViewBoxInsideAParagraph() {
        val t = lay("<div class=box><p>text <a href=#><svg id=s viewBox=\"0 0 24 24\" style='display:block;margin:0 20px'></svg></a> more</p></div>")
        assertEquals(460.0, t.svg("s").w, 0.01); assertEquals(460.0, t.svg("s").h, 0.01)
    }

    @Test fun anExplicitSizeStillWins() {
        assertEquals(368.0, lay("<div class=box><svg id=s viewBox=\"0 0 184 25\" style='height:50px'></svg></div>").svg("s").w, 0.01)
        assertEquals(100.0, lay("<div class=box><svg id=s viewBox=\"0 0 184 25\" width=100></svg></div>").svg("s").w, 0.01)
        assertEquals(30.0, lay("<div class=box><svg id=s viewBox=\"0 0 184 25\" style='width:30px'></svg></div>").svg("s").w, 0.01)
        assertEquals(184.0, lay("<div class=box><svg id=s viewBox=\"0 0 184 25\" width=184 height=25></svg></div>").svg("s").w, 0.01)
    }

    @Test fun contentSizedContainersKeepTheViewBoxSize() {
        // a float, an inline-block, a table cell and a flex item size themselves from their content: the viewBox gives the size there, not the container's width
        for (wrap in listOf("<div style='float:left'>%s</div>", "<span style='display:inline-block'>%s</span>", "<table><tr><td>%s</td></tr></table>", "<div style='display:flex'>%s</div>")) {
            val s = lay("<div class=box>" + wrap.format(svg) + "</div>").svg("s")
            assertEquals(184.0, s.w, 0.01, wrap)
        }
    }
}
