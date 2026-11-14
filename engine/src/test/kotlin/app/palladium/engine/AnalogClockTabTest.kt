package app.palladium.engine

import app.palladium.engine.browser.Tab
import app.palladium.engine.browser.TabListener
import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import app.palladium.engine.paint.*
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Timeout
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import kotlin.test.*

/**
 * An analog clock's hand moved by a timer, in every way a page can move one, driven through a live [Tab] as the app does (invalidation ->
 * layout on another thread -> paint) with a painter that tracks the transform matrix: what is *drawn* must move, not just the DOM.
 * The hand is the only thing drawn with a 3-wide stroke (or, for the HTML case, the only red rectangle); a frame is its direction as
 * "dx,dy" in device pixels. timeanddate.com's clock is the CSS case: `hand.style.transform = 'rotate(90deg) translateZ(0)'` on an SVG path.
 */
@Timeout(60)
class AnalogClockTabTest {
    private val logs = java.util.Collections.synchronizedList(ArrayList<String>())
    private val platform = object : Platform {
        override val measurer = object : TextMeasurer {
            override fun width(text: String, font: FontSpec): Double = text.length * 8.0
            override fun ascent(font: FontSpec) = 12.0
            override fun descent(font: FontSpec) = 4.0
        }
        override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? = null
        override fun log(msg: String) { logs.add(msg) }
    }

    /** PageView stand-in: relayout and repaint on every invalidation; the painter keeps the current matrix and notes the hand's direction. */
    private class FakeView : TabListener {
        val ui = Executors.newSingleThreadExecutor()
        val frames = java.util.Collections.synchronizedList(ArrayList<String>())
        @Volatile var invalidations = 0
        override fun onInvalidate(tab: Tab) {
            invalidations++
            ui.execute { try {
                val tree = tab.page.ensureLayout()
                var m = doubleArrayOf(1.0, 0.0, 0.0, 1.0, 0.0, 0.0)
                val stack = ArrayList<DoubleArray>()
                var frame = ""
                fun mul(n: DoubleArray) { val a = m; m = doubleArrayOf(a[0] * n[0] + a[2] * n[1], a[1] * n[0] + a[3] * n[1], a[0] * n[2] + a[2] * n[3], a[1] * n[2] + a[3] * n[3], a[0] * n[4] + a[2] * n[5] + a[4], a[1] * n[4] + a[3] * n[5] + a[5]) }
                fun pt(x: Double, y: Double) = doubleArrayOf(m[0] * x + m[2] * y + m[4], m[1] * x + m[3] * y + m[5])
                fun vec(a: DoubleArray, b: DoubleArray) = "${Math.round(b[0] - a[0])},${Math.round(b[1] - a[1])}"
                val g = object : Gfx {
                    override fun save() { stack.add(m.copyOf()) }
                    override fun restore() { if (stack.isNotEmpty()) m = stack.removeAt(stack.size - 1) }
                    override fun translate(dx: Double, dy: Double) = mul(doubleArrayOf(1.0, 0.0, 0.0, 1.0, dx, dy))
                    override fun concat(a: Double, b: Double, c: Double, d: Double, e: Double, f: Double) = mul(doubleArrayOf(a, b, c, d, e, f))
                    override fun clipRect(x: Double, y: Double, w: Double, h: Double) {}; override fun clipPath(p: PathData) {}
                    override fun saveLayer(alpha: Double, colorMatrix: FloatArray?, blur: Double) { stack.add(m.copyOf()) }
                    override fun fillRect(x: Double, y: Double, w: Double, h: Double, color: Int) { if (color == 0xFFFF0000.toInt()) frame = vec(pt(x, y), pt(x + w, y)) }
                    override fun fillPath(p: PathData, paint: Paint) {}
                    override fun strokePath(p: PathData, paint: Paint, stroke: Stroke) {
                        if (stroke.width != 3.0) return
                        val pts = p.ops.mapNotNull { when (it) { is PathData.Op.Move -> pt(it.x, it.y); is PathData.Op.Line -> pt(it.x, it.y); else -> null } }
                        if (pts.size >= 2) frame = vec(pts[0], pts[1])
                    }
                    override fun drawText(text: String, x: Double, baselineY: Double, font: FontSpec, color: Int, letterSpacing: Double) {}
                    override fun drawImage(image: Any, sx: Double, sy: Double, sw: Double, sh: Double, dx: Double, dy: Double, dw: Double, dh: Double, smooth: Boolean) {}
                    override fun drawShadow(p: PathData, color: Int, blur: Double) {}
                }
                tab.page.paintTree(tree, g, PaintOptions(viewportW = 412.0, viewportH = 2000.0))
                if (frame.isNotEmpty()) frames.add(frame)
            } catch (e: Throwable) { e.printStackTrace(); throw e } }
        }
    }

    private val servers = ArrayList<HttpServer>()
    @AfterTest fun stopServers() { servers.forEach { it.stop(0) } }

    /** Loads [body] in a live tab; the script ticks every 100 ms with n = 1, 2, 3...; waits until the painted hand showed every direction in [want]. */
    private fun clock(head: String, body: String, tick: String, want: List<String>) {
        val html = "<!doctype html><html><head><meta name=viewport content=\"width=device-width\"><style>body{margin:0}$head</style></head><body>$body<script>var n = 0; setInterval(function () { n++; $tick }, 100)</script></body></html>"
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/") { ex -> val b = html.toByteArray(); ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8"); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) } }
        s.start(); servers.add(s)
        val view = FakeView()
        val tab = Tab(platform, HttpClient(), view)
        tab.javascriptEnabled = true; tab.deviceWidth = 412.0; tab.deviceHeight = 800.0
        tab.load("http://127.0.0.1:${s.address.port}/")
        tab.visible = true
        val end = System.nanoTime() + 10_000_000_000
        while (!want.all { it in view.frames }) {
            if (System.nanoTime() > end) fail("the painted hand should show $want but showed ${view.frames.distinct()} (${view.invalidations} invalidations); log=${logs.takeLast(5)}")
            Thread.sleep(20)
        }
        assertTrue(logs.none { it.startsWith("js error") }, logs.toString())
        tab.close()
    }

    // rotating 50 px hand "from the pivot to 12 o'clock": 30 degrees per tick, so tick 3 is at 3 o'clock, tick 6 at 6, tick 9 at 9
    private val quarters = listOf("0,-50", "50,0", "0,50", "-50,0")
    private fun deg(n: String = "n") = "(n % 12) * 30"
    private val hand = "var deg = (n % 12) * 30, a = deg * Math.PI / 180;"

    @Test fun transformAttributeRewrittenEachTickMovesAnSvgHand() = clock("",
        "<svg width=120 height=120 viewBox='0 0 120 120'><path id=h d='M60 60 L60 10' stroke=red stroke-width=3 /></svg>",
        "$hand document.getElementById('h').setAttribute('transform', 'rotate(' + deg + ' 60 60)')", listOf("50,0", "0,50", "-50,0"))

    @Test fun lineEndpointAttributesRewrittenEachTickMoveAnSvgHand() = clock("",
        "<svg width=120 height=120 viewBox='0 0 120 120'><line id=h x1=60 y1=60 x2=60 y2=10 stroke=red stroke-width=3 /></svg>",
        "$hand var h = document.getElementById('h'); h.setAttribute('x2', 60 + 50 * Math.sin(a)); h.setAttribute('y2', 60 - 50 * Math.cos(a))", listOf("50,0", "0,50", "-50,0"))

    @Test fun pathDataRewrittenEachTickMovesAnSvgHand() = clock("",
        "<svg width=120 height=120 viewBox='0 0 120 120'><path id=h d='M60 60 L60 10' stroke=red stroke-width=3 /></svg>",
        "$hand document.getElementById('h').setAttribute('d', 'M60 60 L' + (60 + 50 * Math.sin(a)) + ' ' + (60 - 50 * Math.cos(a)))", listOf("50,0", "0,50", "-50,0"))

    /** timeanddate.com's analog clock: hands in `<g transform="translate(60,60)">`, drawn from the origin up, turned by `style.transform` around their bottom left corner. */
    @Test fun cssTransformOnAnSvgHandLikeTimeAndDateMovesIt() = clock(
        ".hand { stroke: red; stroke-width: 3; transform-origin: center center } .hand { transform-origin: bottom left; transform-box: fill-box }",
        "<svg width=120 height=120 viewBox='0 0 120 120'><g transform='translate(60, 60)'><path id=h class=hand d='M 0 0 L 0 -50' /></g></svg>",
        "document.getElementById('h').style.transform = 'rotate(' + ((n % 12) * 30) + 'deg) translateZ(0)'", listOf("50,0", "0,50", "-50,0"))

    @Test fun cssTransformOnAnSvgShapeDefaultsToTheViewBoxOrigin() = clock(
        ".hand { stroke: red; stroke-width: 3 }",
        "<svg width=120 height=120 viewBox='0 0 120 120'><path id=h class=hand d='M 0 0 L 0 -50' transform='translate(60 60)' /></svg>",
        // no transform-origin and no transform-box: the origin is the viewBox's top left (0 0), so the translate attribute is replaced by the CSS transform
        "document.getElementById('h').style.transform = 'translate(60px, 60px) rotate(' + ((n % 12) * 30) + 'deg)'", listOf("50,0", "0,50", "-50,0"))

    @Test fun cssRotateOnAnHtmlBoxMovesIt() = clock(
        "#h { width: 50px; height: 20px; background: #f00; transform-origin: 0 0 }",
        "<div id=h></div>",
        "document.getElementById('h').style.transform = 'rotate(' + ((n % 12) * 30) + 'deg)'", listOf("50,0", "0,50", "-50,0"))
}
