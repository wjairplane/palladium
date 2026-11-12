package app.palladium.engine

import app.palladium.engine.layout.*
import kotlin.test.*

/** A positioned element laid out as a table is the containing block of its absolutely positioned descendants (Wikipedia's ToC label covered the first lines of the page instead of the ToC's header). */
class AbsInTableTest {
    private fun top(html: String, id: String): Double {
        val t = Pipeline.layoutHtml("<!doctype html><style>body{margin:0}</style>$html", 800.0)
        val e = t.doc.getElementById(id)!!
        return Geometry.of(t, 800.0, 600.0).layoutRects(e).first().y
    }

    @Test fun absoluteInRelativeTable() {
        assertEquals(300.0, top("<div style='height:300px'></div><div style='display:table;position:relative'><span id=a style='position:absolute;left:0;top:0;right:0;height:44px'></span><div>content</div></div>", "a"), 0.5)
    }

    @Test fun absoluteInRelativeBlockAndFlex() {
        assertEquals(300.0, top("<div style='height:300px'></div><div style='position:relative'><span id=a style='position:absolute;top:0;height:44px;width:10px'></span><div>content</div></div>", "a"), 0.5)
        assertEquals(300.0, top("<div style='height:300px'></div><div style='display:flex;position:relative'><span id=a style='position:absolute;top:0;height:44px;width:10px'></span><div>content</div></div>", "a"), 0.5)
    }

    @Test fun absoluteInsideAnInlineChildOfARelativeTable() {
        // Wikipedia: <div class=toc style="display:table;position:relative"><div class=toctitle style="display:flex"><span><label style="position:absolute;..."></label></span></div></div>
        assertEquals(300.0, top("<div style='height:300px'></div><div style='display:table;position:relative'><div style='display:flex'><h2>Contents</h2><span><label id=a style='position:absolute;left:0;top:0;right:0;height:44px'></label></span></div></div>", "a"), 0.5)
    }
}
