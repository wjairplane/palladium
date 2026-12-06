package app.palladium.engine

import app.palladium.engine.layout.*
import kotlin.test.*

/** Layout bugs found on developer.mozilla.org (see NOTES-shadow.md, "MDN layout bugs"). Expected values from CSS Grid 1 (11.5, 6.6) and CSS 2.1 (10.3.7). */
class MdnWidthTest {
    private fun lay(html: String, vw: Double) = Pipeline.layoutHtml("<!doctype html><style>body{margin:0}</style>$html", vw)
    private fun RenderTree.box(id: String) = boxes[doc.getElementById(id)!!] as Box
    private val wide = "<div style='white-space:nowrap'>aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa</div>"

    /** MDN's `body.page-layout` is `grid-template-columns: minmax(0, 1fr)`: its header and main were as wide as their widest line, so the page was wider than a phone. */
    @Test fun minmaxZeroFrTrackIsNotHeldAtItsItemsMinContent() {
        val t = lay("<div id=g style='display:grid;grid-template-columns:minmax(0,1fr)'><div id=a>$wide</div></div>", 200.0)
        assertEquals(200.0, t.box("a").w, 0.01)
    }
    @Test fun minmaxZeroFrTrackSizesItsNestedGridsToo() {
        // the item is itself a grid whose columns are `1fr min-content min-content` (MDN's header bar) with a 300px item in a min-content column
        val t = lay("<div id=g style='display:grid;grid-template-columns:minmax(0,1fr)'><div id=a style='display:grid;grid-template-columns:1fr min-content min-content'><div>x</div><div style='width:300px'>y</div><div>z</div></div></div>", 200.0)
        assertEquals(200.0, t.box("a").w, 0.01)
    }
    @Test fun plainFrTrackStillGrowsToMinContent() {
        // `1fr` is minmax(auto, 1fr): the automatic minimum size keeps the track at the item's min-content width
        val t = lay("<div id=g style='display:grid;grid-template-columns:1fr'><div id=a>$wide</div></div>", 200.0)
        assertTrue(t.box("a").w > 500.0)
        val u = lay("<div style='display:grid;grid-template-columns:minmax(120px,1fr)'><div id=a>$wide</div></div>", 200.0)
        assertEquals(200.0, u.box("a").w, 0.01)   // a fixed minimum is only 120px: the track takes the 200px
    }

    /** MDN's language switcher: a flex item whose content is a block holding a `display:flex` button with padding. Its max-content width lacked the button's padding
     *  (the child was read before it was resolved) unless an earlier pass had resolved it, so the label wrapped. */
    @Test fun paddingOfAFlexChildIsInItsParentsMaxContent() {
        val css = "<style>.bar{display:flex;width:600px}.b{display:flex;column-gap:4px;padding:0 8px;border:none;font:inherit;margin:0}.b:before{content:'';height:20px;width:20px}</style>"
        val bt = "<button id=bt class=b><span id=sp>English (US)</span></button>"
        val direct = lay(css + "<div class=bar><div id=h style='display:flex'>$bt</div></div>", 1385.0)
        val wrapped = lay(css + "<div class=bar><div id=h style='display:flex'><div>$bt</div></div></div>", 1385.0)
        assertEquals(direct.box("h").w, wrapped.box("h").w, 0.01)
        assertEquals(direct.box("sp").w, wrapped.box("sp").w, 0.01)   // the label does not wrap or shrink
        assertEquals(16.0 + 20.0 + 4.0 + wrapped.box("sp").w, wrapped.box("h").w, 0.01)
    }
}
