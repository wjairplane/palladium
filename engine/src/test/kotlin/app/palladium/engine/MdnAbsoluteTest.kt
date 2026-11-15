package app.palladium.engine

import app.palladium.engine.layout.*
import kotlin.test.*

/** The sidebar ad on developer.mozilla.org (see NOTES-shadow.md, "MDN layout bugs"). Expected values from CSS 2.1 10.3.7. */
class MdnAbsoluteTest {
    private fun lay(html: String, vw: Double) = Pipeline.layoutHtml("<!doctype html><style>body{margin:0}</style>$html", vw)
    private fun RenderTree.box(id: String) = boxes[doc.getElementById(id)!!] as Box

    /** MDN's ad: `.placement-content { position: absolute; top: 0; width: 100%; display: flex }` after an inline `<img>`: it sat at the end of the image, off the column. */
    @Test fun blockLevelAbsoluteBoxAfterInlineContentStartsAtTheLineStart() {
        val t = lay("<div style='position:relative;width:176px'><a style='display:block'><img width=125 height=125 style='height:auto;width:100%'><div id=p style='position:absolute;top:0;width:100%;display:flex'>text</div></a></div>", 800.0)
        assertEquals(0.0, t.box("p").x, 0.01); assertEquals(176.0, t.box("p").w, 0.01)
    }
    @Test fun inlineLevelAbsoluteBoxStaysAtTheInlinePosition() {
        val t = lay("<div style='width:300px'><img width=100 height=10><span id=p style='position:absolute;top:0'>x</span></div>", 800.0)
        assertEquals(100.0, t.box("p").x, 0.01)
    }
}
