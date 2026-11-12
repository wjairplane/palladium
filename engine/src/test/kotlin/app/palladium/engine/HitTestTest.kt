package app.palladium.engine

import app.palladium.engine.dom.*
import app.palladium.engine.layout.*
import app.palladium.engine.paint.*
import kotlin.test.*

/** What a tap lands on: the topmost visible box, as in a browser. */
class HitTestTest {
    private fun hit(html: String, x: Double, y: Double): Element? {
        val t = Pipeline.layoutHtml("<!doctype html><style>body{margin:0}</style>$html", 800.0)
        val node = HitTest.at(t, { Painter(t, t.layout.measurer, object : PaintHost {}, PaintOptions(0.0, 0.0, 800.0, 600.0)).also { it.cullMargin = 0.0 } }, x, y)
        return node as? Element
    }

    /** Wikipedia's main-menu mask: a fixed full-screen label that is hidden (visibility:hidden, opacity:0) until the menu opens. */
    @Test fun hiddenFullScreenOverlayDoesNotTakeTheTap() {
        val h = hit("<p style='margin:0'><a id=l href=/x>link text</a></p><label id=mask style='position:fixed;top:0;left:0;right:0;bottom:0;visibility:hidden;opacity:0'></label>", 10.0, 8.0)
        assertEquals("l", h?.getAttribute("id"))
    }

    @Test fun visibleOverlayStillTakesTheTap() {
        val h = hit("<p style='margin:0'><a id=l href=/x>link text</a></p><div id=mask style='position:fixed;top:0;left:0;right:0;bottom:0;background:rgba(0,0,0,.5)'></div>", 10.0, 8.0)
        assertEquals("mask", h?.getAttribute("id"))
    }

    @Test fun transparentButVisibleOverlayStillTakesTheTap() {
        val h = hit("<p style='margin:0'><a id=l href=/x>link text</a></p><div id=mask style='position:fixed;top:0;left:0;right:0;bottom:0;opacity:0'></div>", 10.0, 8.0)
        assertEquals("mask", h?.getAttribute("id"))
    }

    @Test fun visibleChildOfAHiddenBoxCanBeHit() {
        val h = hit("<div style='visibility:hidden'><a id=l href=/x style='visibility:visible'>link text</a></div>", 10.0, 8.0)
        assertEquals("l", h?.getAttribute("id"))
    }

    @Test fun hiddenInlineAndTextDoNotTakeTheTap() {
        val h = hit("<div id=d style='height:30px'><span id=s style='visibility:hidden'>hidden words here</span></div>", 10.0, 8.0)
        assertEquals("d", h?.getAttribute("id"))
    }
}
