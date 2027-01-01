package app.palladium.engine

import app.palladium.engine.layout.FontSpec
import app.palladium.engine.layout.Pipeline
import app.palladium.engine.paint.Gfx
import app.palladium.engine.paint.HitGfx
import app.palladium.engine.paint.PaintHost
import app.palladium.engine.paint.PaintOptions
import app.palladium.engine.paint.Painter
import kotlin.test.Test
import kotlin.test.assertEquals

class TextAreaPaintTest {
    @Test fun oneRowSetsContentHeightInsideBorderBox() {
        val tree = Pipeline.layoutHtml("""
            <!doctype html><div style="display:grid;width:400px">
                <textarea id="query" rows="1" style="box-sizing:border-box;width:100%;max-width:280px;line-height:24px;padding:0;border:solid transparent;border-width:12px 0"></textarea>
            </div>
        """.trimIndent(), 400.0)
        val query = tree.doc.getElementById("query")!!
        val box = tree.boxes.getValue(query)
        assertEquals(280.0, box.w)
        assertEquals(48.0, box.h)
        assertEquals(24.0, box.contentH)
    }

    @Test fun focusedShortTextareaPaintsItsLastLine() {
        val tree = Pipeline.layoutHtml("""
            <!doctype html>
            <textarea id="query" style="font-size:16px;line-height:24px;height:23px;padding:0;border:0"></textarea>
        """.trimIndent(), 400.0)
        val query = tree.doc.getElementById("query")!!
        val drawn = mutableListOf<String>()
        val gfx = object : Gfx by HitGfx(-1.0, -1.0) {
            override fun drawText(text: String, x: Double, baselineY: Double, font: FontSpec, color: Int, letterSpacing: Double) {
                drawn.add(text)
            }
        }
        val painter = Painter(tree, tree.layout.measurer, object : PaintHost {}, PaintOptions(viewportW = 400.0, viewportH = 600.0, focus = query))
        query.formValue = "cat"
        painter.paint(gfx)
        assertEquals(listOf("cat"), drawn)

        drawn.clear()
        query.formValue = "first\nlast"
        painter.paint(gfx)
        assertEquals(listOf("last"), drawn)
    }
}
