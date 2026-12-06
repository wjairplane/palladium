package app.palladium.engine

import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import app.palladium.engine.paint.*
import kotlin.test.*

/** A box with `overflow: hidden` clips its positioned and transformed descendants too (a carousel's slides), also when the box is itself positioned. */
class OverflowClipLayersTest {
    private val platform = object : Platform {
        override val measurer = object : TextMeasurer {
            override fun width(text: String, font: FontSpec): Double = text.length * 8.0
            override fun ascent(font: FontSpec) = 12.0
            override fun descent(font: FontSpec) = 4.0
        }
        override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? = null
        override fun log(msg: String) {}
    }

    /** Paints [body] with a software model of translate and clipRect: returns the red rectangles that are visible (x, y, w, h in page pixels, clipped). */
    private fun redRects(body: String): List<String> {
        val p = Page(platform, HttpClient()); p.loadHtml("<!doctype html><html><head><style>body{margin:0}</style></head><body>$body</body></html>", "https://example.test/")
        val tree = p.ensureLayout()
        class St(var tx: Double, var ty: Double, var clip: DoubleArray?)
        var cur = St(0.0, 0.0, null); val stack = ArrayList<St>()
        val out = ArrayList<String>()
        val g = object : Gfx {
            override fun save() { stack.add(St(cur.tx, cur.ty, cur.clip)) }
            override fun restore() { if (stack.isNotEmpty()) cur = stack.removeAt(stack.size - 1) }
            override fun translate(dx: Double, dy: Double) { cur.tx += dx; cur.ty += dy }
            override fun concat(a: Double, b: Double, c: Double, d: Double, e: Double, f: Double) { cur.tx += e; cur.ty += f }   // translations only in these tests
            override fun clipRect(x: Double, y: Double, w: Double, h: Double) {
                val n = doubleArrayOf(x + cur.tx, y + cur.ty, x + cur.tx + w, y + cur.ty + h)
                val o = cur.clip
                cur.clip = if (o == null) n else doubleArrayOf(maxOf(o[0], n[0]), maxOf(o[1], n[1]), minOf(o[2], n[2]), minOf(o[3], n[3]))
            }
            override fun clipPath(p: PathData) {}
            override fun saveLayer(alpha: Double, colorMatrix: FloatArray?, blur: Double) { save() }
            override fun fillRect(x: Double, y: Double, w: Double, h: Double, color: Int) {
                if (color != 0xFFFF0000.toInt()) return
                var l = x + cur.tx; var t = y + cur.ty; var r = l + w; var b = t + h
                cur.clip?.let { l = maxOf(l, it[0]); t = maxOf(t, it[1]); r = minOf(r, it[2]); b = minOf(b, it[3]) }
                out.add("${l.toInt()},${t.toInt()},${(r - l).toInt()},${(b - t).toInt()}")
            }
            override fun fillPath(p: PathData, paint: Paint) {}
            override fun strokePath(p: PathData, paint: Paint, stroke: Stroke) {}
            override fun drawText(text: String, x: Double, baselineY: Double, font: FontSpec, color: Int, letterSpacing: Double) {}
            override fun drawImage(image: Any, sx: Double, sy: Double, sw: Double, sh: Double, dx: Double, dy: Double, dw: Double, dh: Double, smooth: Boolean) {}
            override fun drawShadow(p: PathData, color: Int, blur: Double) {}
        }
        p.paintTree(tree, g, PaintOptions(viewportW = 400.0, viewportH = 400.0))
        return out
    }

    private fun clipped(outerStyle: String, innerStyle: String) =
        redRects("<div style=\"width:100px;height:50px;overflow:hidden;$outerStyle\"><div style=\"width:300px;height:50px;background:#f00;$innerStyle\"></div></div>")

    @Test fun plainChildIsClipped() = assertEquals(listOf("0,0,100,50"), clipped("", ""))
    @Test fun positionedBoxClipsItsPlainChild() = assertEquals(listOf("0,0,100,50"), clipped("position:relative", ""))
    @Test fun positionedBoxClipsATransformedChild() = assertEquals(listOf("0,0,100,50"), clipped("position:relative", "transform:translateX(0)"))
    @Test fun plainBoxClipsAPositionedChild() = assertEquals(listOf("0,0,100,50"), clipped("", "position:relative"))
    @Test fun positionedBoxClipsAPositionedChild() = assertEquals(listOf("0,0,100,50"), clipped("position:relative", "position:relative"))
    @Test fun positionedBoxClipsAMovedTransformedChild() = assertEquals(listOf("20,0,80,50"), clipped("position:relative", "transform:translateX(20px)"))
    @Test fun aWillChangeChildIsClippedToo() = assertEquals(listOf("0,0,100,50"), clipped("position:relative", "will-change:transform"))
    @Test fun theClipDoesNotReachOutsideSiblings() =
        assertEquals(listOf("0,50,300,50", "0,0,100,50"), redRects("<div style=\"width:100px;height:50px;overflow:hidden;position:relative\"><div style=\"width:300px;height:50px;background:#f00;transform:translateX(0)\"></div></div>" +
            "<div style=\"width:300px;height:50px;background:#f00\"></div>"))
}
