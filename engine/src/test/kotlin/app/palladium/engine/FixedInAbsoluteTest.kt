package app.palladium.engine

import app.palladium.engine.layout.*
import kotlin.test.*

/** A fixed box inside an absolutely positioned one is laid out against the viewport (Wikipedia's search dialog sits in an absolute zero-size container). */
class FixedInAbsoluteTest {
    @Test fun fixedChildOfAnAbsoluteBoxFillsTheViewport() {
        val t = Pipeline.layoutHtml("<!doctype html><style>body{margin:0}</style><div id=holder style='position:absolute'><div id=f style='position:fixed;top:0;left:0;right:0;bottom:0'>x</div></div>", 412.0)
        val f = t.boxes[t.doc.getElementById("f")!!]!!
        assertEquals(412.0, f.w, 0.5)
        assertTrue(f.h > 100.0, "height ${f.h}")
        val (x, y) = t.layout.docPos(f)
        assertEquals(0.0, x, 0.5); assertEquals(0.0, y, 0.5)
    }
}
