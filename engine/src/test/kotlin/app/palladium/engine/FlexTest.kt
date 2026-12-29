package app.palladium.engine

import app.palladium.engine.layout.*
import kotlin.test.*

class FlexTest {
    private fun lay(html: String, vw: Double = 800.0) = Pipeline.layoutHtml("<!doctype html><style>body{margin:0}</style>$html", vw)
    private fun RenderTree.box(id: String) = boxes[doc.getElementById(id)!!] as Box
    private fun Box.absX(): Double { var x = 0.0; var b: Box? = this; while (b != null) { x += b.x; b.parent?.let { x += it.childOffsetX }; b = b.parent }; return x }
    private fun Box.absY(): Double { var y = 0.0; var b: Box? = this; while (b != null) { y += b.y; b.parent?.let { y += it.childOffsetY }; b = b.parent }; return y }

    @Test fun rowFixedItems() {
        val t = lay("<div style='display:flex'><div id=a style='width:100px;height:20px'></div><div id=b style='width:200px;height:30px'></div></div>")
        assertEquals(0.0, t.box("a").absX()); assertEquals(100.0, t.box("b").absX())
        assertEquals(20.0, t.box("a").h)  // align-items: normal => stretch only if height auto
    }
    @Test fun growDistributes() {
        val t = lay("<div style='display:flex;width:600px'><div id=a style='flex:1;height:10px'></div><div id=b style='flex:2;height:10px'></div></div>")
        assertEquals(200.0, t.box("a").w, 0.01); assertEquals(400.0, t.box("b").w, 0.01); assertEquals(200.0, t.box("b").absX(), 0.01)
    }
    @Test fun shrinkItems() {
        val t = lay("<div style='display:flex;width:300px'><div id=a style='width:200px;height:10px'></div><div id=b style='width:200px;height:10px'></div></div>")
        assertEquals(150.0, t.box("a").w, 0.01); assertEquals(150.0, t.box("b").w, 0.01)
    }
    @Test fun justifyCenterAndSpaceBetween() {
        val t = lay("<div style='display:flex;width:400px;justify-content:center'><div id=a style='width:100px;height:10px'></div></div>")
        assertEquals(150.0, t.box("a").absX(), 0.01)
        val t2 = lay("<div style='display:flex;width:400px;justify-content:space-between'><div id=a style='width:100px;height:10px'></div><div id=b style='width:100px;height:10px'></div></div>")
        assertEquals(300.0, t2.box("b").absX(), 0.01)
    }
    @Test fun alignItemsCenterAndStretch() {
        val t = lay("<div style='display:flex;height:100px;align-items:center'><div id=a style='width:10px;height:20px'></div></div>")
        assertEquals(40.0, t.box("a").absY(), 0.01)
        val t2 = lay("<div style='display:flex;height:100px'><div id=a style='width:10px'></div></div>")
        assertEquals(100.0, t2.box("a").h, 0.01)
    }
    @Test fun columnDirection() {
        val t = lay("<div style='display:flex;flex-direction:column'><div id=a style='height:20px'></div><div id=b style='height:30px'></div></div>")
        assertEquals(20.0, t.box("b").absY(), 0.01); assertEquals(800.0, t.box("a").w, 0.01)
    }
    @Test fun wrapLines() {
        val t = lay("<div style='display:flex;flex-wrap:wrap;width:250px'><div id=a style='width:100px;height:10px'></div><div id=b style='width:100px;height:10px'></div><div id=c style='width:100px;height:10px'></div></div>")
        assertEquals(0.0, t.box("c").absX(), 0.01); assertEquals(10.0, t.box("c").absY(), 0.01)
    }
    @Test fun explicitMinimumOverridesMaximumForWrappingAndAlignment() {
        val t = lay("""
            <div style="display:flex;flex-wrap:wrap;justify-content:center;width:360px">
                <div id="a" style="flex:0 0 33.333%;min-width:300px;max-width:33.333%;height:50px"></div>
                <div id="b" style="flex:0 0 100px;height:20px"></div>
            </div>
        """.trimIndent())
        assertEquals(300.0, t.box("a").w, 0.01)
        assertEquals(30.0, t.box("a").absX(), 0.01)
        assertEquals(50.0, t.box("b").absY(), 0.01)
        assertEquals(130.0, t.box("b").absX(), 0.01)
    }
    @Test fun gapAndAutoMargin() {
        val t = lay("<div style='display:flex;width:400px;gap:20px'><div id=a style='width:100px;height:10px'></div><div id=b style='width:100px;height:10px;margin-left:auto'></div></div>")
        assertEquals(300.0, t.box("b").absX(), 0.01)
    }
    @Test fun rowReverse() {
        val t = lay("<div style='display:flex;flex-direction:row-reverse;width:400px'><div id=a style='width:100px;height:10px'></div><div id=b style='width:50px;height:10px'></div></div>")
        assertEquals(300.0, t.box("a").absX(), 0.01); assertEquals(250.0, t.box("b").absX(), 0.01)
    }
    @Test fun inlineFlexShrinkToFit() {
        val t = lay("<div style='display:inline-flex' id=f><div style='width:60px;height:10px'></div><div style='width:40px;height:10px'></div></div>")
        assertEquals(100.0, t.box("f").w, 0.01)
    }
    @Test fun containerHeightFromItems() {
        val t = lay("<div id=f style='display:flex'><div style='height:70px;width:10px'></div></div>")
        assertEquals(70.0, t.box("f").h, 0.01)
    }
}
