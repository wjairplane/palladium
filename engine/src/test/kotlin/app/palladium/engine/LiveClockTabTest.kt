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
 * A clock page driven through a [Tab] exactly as the Android app drives it (MainActivity.newTab/selectTab/onResume and
 * PageView's onInvalidate -> layout on another thread -> paint), served over HTTP, checking that what is *painted* ticks.
 */
@Timeout(60)
class LiveClockTabTest {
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

    /** Stands in for PageView: every invalidation from any thread lays the page out on a "layout" thread and repaints, recording drawn text. */
    private class FakeView : TabListener {
        val ui = Executors.newSingleThreadExecutor()
        @Volatile var painted = ""
        /** Every frame painted so far, so alternating content (a class toggled each tick) can be checked. */
        val frames = java.util.Collections.synchronizedSet(HashSet<String>())
        @Volatile var invalidations = 0
        override fun onInvalidate(tab: Tab) {
            invalidations++
            ui.execute { try {
                val page = tab.page
                val tree = page.ensureLayout()   // PageView.requestLayoutAsync -> page.ensureLayout() when page.dirty
                val sb = StringBuilder()
                val g = object : Gfx {
                    override fun save() {}; override fun restore() {}; override fun translate(dx: Double, dy: Double) {}
                    override fun concat(a: Double, b: Double, c: Double, d: Double, e: Double, f: Double) {}
                    override fun clipRect(x: Double, y: Double, w: Double, h: Double) {}; override fun clipPath(p: PathData) {}
                    override fun saveLayer(alpha: Double, colorMatrix: FloatArray?, blur: Double) {}
                    override fun fillRect(x: Double, y: Double, w: Double, h: Double, color: Int) {}
                    override fun fillPath(p: PathData, paint: Paint) {}; override fun strokePath(p: PathData, paint: Paint, stroke: Stroke) {}
                    override fun drawText(text: String, x: Double, baselineY: Double, font: FontSpec, color: Int, letterSpacing: Double) { sb.append(text).append('|') }
                    override fun drawImage(image: Any, sx: Double, sy: Double, sw: Double, sh: Double, dx: Double, dy: Double, dw: Double, dh: Double, smooth: Boolean) {}
                    override fun drawShadow(p: PathData, color: Int, blur: Double) {}
                }
                page.paintTree(tree, g, PaintOptions(viewportW = 412.0, viewportH = 2000.0))   // PageView.onDraw
                painted = sb.toString(); frames.add(painted)
            } catch (e: Throwable) { e.printStackTrace(); throw e } }
        }
    }

    private val servers = ArrayList<HttpServer>()
    @AfterTest fun stopServers() { servers.forEach { it.stop(0) } }

    private fun serve(html: String): Pair<HttpServer, String> {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/") { ex -> val b = html.toByteArray(); ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8"); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) } }
        s.start()
        return s to "http://127.0.0.1:${s.address.port}/"
    }

    private fun waitUntil(what: () -> String, ms: Long = 8000, cond: () -> Boolean) {
        val end = System.nanoTime() + ms * 1_000_000
        while (!cond()) { if (System.nanoTime() > end) fail("timed out waiting for ${what()}; log=${logs.takeLast(8)}"); Thread.sleep(10) }
    }
    private fun waitUntil(what: String, ms: Long = 8000, cond: () -> Boolean) = waitUntil({ what }, ms, cond)

    /** One tick writes `<label><n>` into each element through a different kind of DOM mutation. */
    private val clockPage = """<!doctype html><html><head><meta name=viewport content="width=device-width">
<style>.even::after{content:"Ceven"} .odd::after{content:"Codd"} #s{display:none}</style></head><body>
<p id=a>A0</p><p id=b>B0</p><p id=c>C0</p><p id=d>D0</p><p id=e>E0</p><p id=f>F0</p><p id=g>G0</p><p id=h class=even></p><p id=s>Shown</p>
<script>
function every(f) { var n = 0; setInterval(function () { f(++n) }, 150) }
every(function (n) { document.getElementById('a').textContent = 'A' + n });
every(function (n) { document.getElementById('b').innerHTML = '<b>B' + n + '</b>' });
every(function (n) { document.getElementById('c').firstChild.nodeValue = 'C' + n });
every(function (n) { document.getElementById('d').firstChild.data = 'D' + n });
every(function (n) { document.getElementById('e').innerText = 'E' + n });
every(function (n) { document.getElementById('f').replaceChildren('F' + n) });
every(function (n) { var g = document.getElementById('g'); g.textContent = ''; g.insertAdjacentHTML('beforeend', '<i>G' + n + '</i>') });
every(function (n) { document.getElementById('h').className = n % 2 ? 'odd' : 'even' });
every(function (n) { document.getElementById('s').style.display = 'block' });
</script></body></html>"""

    private fun runLikeTheApp(resumeBeforeLoadEnds: Boolean): Pair<Tab, FakeView> {
        val (server, url) = serve(clockPage)
        val view = FakeView()
        // MainActivity.newTab: settings copied, visible=false, load; then selectTab -> applyVisibility (onScreen false before onResume)
        val tab = Tab(platform, HttpClient(), view)
        tab.javascriptEnabled = true; tab.deviceWidth = 412.0; tab.deviceHeight = 800.0
        tab.visible = false
        tab.load(tab.resolveInput(url))
        tab.visible = false
        if (resumeBeforeLoadEnds) tab.visible = true   // onResume -> applyVisibility while the page still loads
        waitUntil("page loaded") { !tab.loading && tab.page.tree != null }
        if (!resumeBeforeLoadEnds) tab.visible = true  // a tab restored at startup: onResume after the page is in
        servers.add(server)
        return tab to view
    }

    private fun checkTicks(tab: Tab, view: FakeView) {
        val want = listOf("A", "B", "C", "D", "E", "F", "G")
        waitUntil({ "the painted page to show tick 3 for every mutation kind (painted: ${view.painted.take(300)})" }) {
            val p = view.painted
            want.all { k -> Regex("\\|$k([3-9]|\\d\\d)\\|").containsMatchIn("|$p") } && "Shown" in p && synchronized(view.frames) { view.frames.any { "Codd" in it } && view.frames.count { "Ceven" in it && "Shown" in it } > 0 }
        }
        assertTrue(view.invalidations > 3)
        tab.close()
    }

    @Test fun clockTicksOnScreenWhenTheAppResumesWhileLoading() { val (t, v) = runLikeTheApp(true); checkTicks(t, v) }
    @Test fun clockTicksOnScreenWhenTheAppResumesAfterLoading() { val (t, v) = runLikeTheApp(false); checkTicks(t, v) }

    @Test fun clockTicksAfterReloadAndBack() {
        val (tab, view) = runLikeTheApp(false)
        val first = tab.page
        tab.reload()   // also what turning JavaScript on from the menu does
        waitUntil("reloaded") { tab.page !== first && !tab.loading }
        checkTicks(tab, view)
    }

    /** Hacker News' comment toggle, reduced: a document click listener finds the link, builds `new URL(el.href, location)` and walks rows with nextElementSibling. */
    @Test fun tappingACollapseToggleLikeHackerNewsHidesTheThread() {
        fun row(id: Int, ind: Int) = "<tr class='comtr' id='$id'><td class=ind indent=$ind></td><td><a class='togg clicky' id=t$id n=3 href='javascript:void(0)'>[–]</a><div class=comment>Comment $id</div></td></tr>"
        val (server, url) = serve("""<html><head><style>.noshow{display:none}</style></head><body><table>${row(1, 0)}${row(2, 1)}${row(3, 2)}${row(4, 0)}</table><script>
function ind(tr) { return +tr.getElementsByClassName('ind')[0].getAttribute('indent') }
function nextcomm(el) { while (el = el.nextElementSibling) if (el.className.indexOf('comtr') >= 0) return el }
document.addEventListener('click', function (ev) {
  var el = ev.target; while (el && (el.className || '').indexOf('clicky') < 0) el = el.parentNode;
  if (!el) return;
  var u = new URL(el.href, location);
  if (u.pathname != '/vote') {
    var tr = document.getElementById(el.id.substring(1)), n = ind(tr), x = tr;
    tr.className += ' coll'; el.innerHTML = '[' + el.getAttribute('n') + ' more]';
    while ((x = nextcomm(x)) && ind(x) > n) x.className += ' noshow';
  }
  ev.preventDefault();
});
</script></body></html>""")
        servers.add(server)
        val view = FakeView()
        val tab = Tab(platform, HttpClient(), view); tab.javascriptEnabled = true; tab.deviceWidth = 412.0
        tab.load(url)
        waitUntil("page loaded") { !tab.loading && tab.page.tree != null }
        val toggle = tab.page.doc.getElementById("t1")!!
        assertTrue(clickAndWait(tab, toggle.firstChild), "the page's click listener should handle the tap; log=${logs.takeLast(4)}")
        assertEquals("[3 more]", toggle.textContent)
        assertEquals(listOf("comtr coll", "comtr noshow", "comtr noshow", "comtr"), (1..4).map { tab.page.doc.getElementById("$it")!!.getAttribute("class") })
        tab.close()
    }
}
