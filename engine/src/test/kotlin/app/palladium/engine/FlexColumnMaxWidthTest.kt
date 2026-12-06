package app.palladium.engine

import app.palladium.engine.layout.*
import kotlin.test.*

/**
 * A column flex item's `max-width` and `min-width` limit its width (cross size) also when it has `width: 100%` or is stretched. nytimes.com's
 * welcome modal is such an item (`width:100%; max-width:335px; margin:0 auto` in a column container): its text ran 715 px wide across the page.
 * Numbers from Chromium at 1385 px (see NOTES-nyt.md).
 */
class FlexColumnMaxWidthTest {
    private fun lay(html: String) = Pipeline.layoutHtml("<!doctype html><style>body{margin:0}.p{display:flex;flex-direction:column;width:100%;height:300px}</style>$html", 1385.0)
    private fun RenderTree.box(id: String) = boxes[doc.getElementById(id)!!] as BlockBox
    private fun BlockBox.absX(): Double { var x = 0.0; var b: Box? = this; while (b != null) { x += b.x; b.parent?.let { x += it.childOffsetX }; b = b.parent }; return x }

    @Test fun percentWidthWithMaxWidthInACenteringColumn() {
        val b = lay("<div class=p style='align-items:center'><div id=k style='width:100%;max-width:335px;margin:0 auto'>text</div></div>").box("k")
        assertEquals(335.0, b.w); assertEquals(525.0, b.absX())
    }

    @Test fun theNytWelcomeModalShape() {
        val b = lay("<div class=p style='align-items:center'><div id=k style='clear:both;width:100%;max-width:335px;margin:0 auto;display:flex;flex-direction:column;align-items:center;min-height:100%'><div>text</div></div></div>").box("k")
        assertEquals(335.0, b.w); assertEquals(300.0, b.h); assertEquals(525.0, b.absX())
    }

    @Test fun aStretchedItemStillObeysMaxWidth() {
        assertEquals(335.0, lay("<div class=p><div id=k style='max-width:335px'>text</div></div>").box("k").w)
    }

    @Test fun autoWidthCenteredItemIsLimitedToo() {
        assertEquals(335.0, lay("<div class=p style='align-items:center'><div id=k style='max-width:335px'>${"word ".repeat(200)}</div></div>").box("k").w)
    }

    @Test fun minWidthRaisesAColumnItem() {
        assertEquals(600.0, lay("<div class=p style='align-items:flex-start'><div id=k style='width:100px;min-width:600px'>text</div></div>").box("k").w)
    }

    @Test fun unconstrainedItemsAreUnchanged() {
        assertEquals(1385.0, lay("<div class=p><div id=k>text</div></div>").box("k").w)
        assertEquals(500.0, lay("<div class=p><div id=k style='width:500px'>text</div></div>").box("k").w)
    }
}
