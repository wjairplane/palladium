package app.palladium.engine

import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import app.palladium.engine.paint.*
import kotlin.test.*

/** The legacy `clip: rect()` of absolutely positioned boxes: the "visually hidden" idiom (`position:absolute; clip:rect(0 0 0 0)`). */
class LegacyClipTest {
    private val platform = object : Platform {
        override val measurer = object : TextMeasurer {
            override fun width(text: String, font: FontSpec): Double = text.length * 8.0
            override fun ascent(font: FontSpec) = 12.0
            override fun descent(font: FontSpec) = 4.0
        }
        override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? = null
        override fun log(msg: String) {}
    }

    /** Paints [body] and returns what happened, in order: "clip x,y,w,h" (in the box's own coordinates, as the painter asked) and "fill" for red rectangles. */
    private fun events(body: String): List<String> {
        val p = Page(platform, HttpClient()); p.loadHtml("<!doctype html><html><head><style>body{margin:0}</style></head><body>$body</body></html>", "https://example.test/")
        val tree = p.ensureLayout()
        val out = ArrayList<String>()
        val g = object : Gfx {
            override fun save() {}; override fun restore() {}
            override fun translate(dx: Double, dy: Double) {}
            override fun concat(a: Double, b: Double, c: Double, d: Double, e: Double, f: Double) {}
            override fun clipRect(x: Double, y: Double, w: Double, h: Double) { if (w < 1e5) out.add("clip ${x.toInt()},${y.toInt()},${w.toInt()},${h.toInt()}") }
            override fun clipPath(p: PathData) {}
            override fun saveLayer(alpha: Double, colorMatrix: FloatArray?, blur: Double) {}
            override fun fillRect(x: Double, y: Double, w: Double, h: Double, color: Int) { if (color == 0xFFFF0000.toInt()) out.add("fill") }
            override fun fillPath(p: PathData, paint: Paint) {}
            override fun strokePath(p: PathData, paint: Paint, stroke: Stroke) {}
            override fun drawText(text: String, x: Double, baselineY: Double, font: FontSpec, color: Int, letterSpacing: Double) {}
            override fun drawImage(image: Any, sx: Double, sy: Double, sw: Double, sh: Double, dx: Double, dy: Double, dw: Double, dh: Double, smooth: Boolean) {}
            override fun drawShadow(p: PathData, color: Int, blur: Double) {}
        }
        p.paintTree(tree, g, PaintOptions(viewportW = 400.0, viewportH = 400.0))
        return out
    }

    private fun box(style: String) = "<div style=\"position:absolute;left:10px;top:20px;width:30px;height:40px;background:#f00;$style\"></div>"

    @Test fun rectOfZerosClipsEverythingAwayBeforeThePaint() {
        assertEquals(listOf("clip 0,0,0,0", "fill"), events(box("clip: rect(0 0 0 0)")))
        assertEquals(listOf("clip 0,0,0,0", "fill"), events(box("clip: rect(0px, 0px, 0px, 0px)")))
    }

    @Test fun rectGivesTheVisibleArea() {
        // top right bottom left: from (left, top) to (right, bottom) of the border box
        assertEquals(listOf("clip 5,2,20,10", "fill"), events(box("clip: rect(2px, 25px, 12px, 5px)")))
    }

    @Test fun autoMeansTheBoxEdge() {
        assertEquals(listOf("clip 0,0,30,10", "fill"), events(box("clip: rect(auto, auto, 10px, auto)")))
    }

    @Test fun onlyPositionedAbsolutelyOrFixedBoxesAreClipped() {
        assertEquals(listOf("fill"), events("<div style=\"width:30px;height:40px;background:#f00;clip:rect(0 0 0 0)\"></div>"))
        assertEquals(listOf("fill"), events(box("clip: auto")))
        assertEquals(listOf("clip 0,0,0,0", "fill"), events(box("position: fixed; clip: rect(0 0 0 0)")))
    }
}
