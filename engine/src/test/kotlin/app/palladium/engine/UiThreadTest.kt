package app.palladium.engine

import app.palladium.engine.browser.Tab
import app.palladium.engine.browser.TabListener
import app.palladium.engine.dom.Element
import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import app.palladium.engine.paint.HitGfx
import app.palladium.engine.paint.PaintOptions
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Timeout
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.*

/**
 * The rule the Android app depends on: nothing its main thread calls waits for page scripts, layout or the network.
 * A page's script holds the script thread (and the page's monitor) for seconds while this test's thread, standing in for
 * the UI thread, calls every entry point the app calls; each must return within [LIMIT_MS].
 * To cover a new UI-facing call, add it to [uiEntryPoints].
 */
@Timeout(90)
class UiThreadTest {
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
    private val pages = ConcurrentHashMap<String, String>()
    private lateinit var server: HttpServer
    private lateinit var base: String
    private val tabs = ArrayList<Tab>()
    @BeforeTest fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = java.util.concurrent.Executors.newCachedThreadPool()
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            if (path == "/slow.css") Thread.sleep(3000)   // a stylesheet that takes its time
            val b = (pages[path] ?: "<title>${path.removePrefix("/")}</title>").toByteArray()
            ex.responseHeaders.add("Content-Type", if (path.endsWith(".css")) "text/css" else "text/html"); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
        }
        server.start(); base = "http://127.0.0.1:${server.address.port}"
    }
    @AfterTest fun stop() { tabs.forEach { it.close() }; server.stop(0) }

    private fun waitFor(ms: Long = 10000, what: String = "", cond: () -> Boolean) { val end = System.currentTimeMillis() + ms; while (!cond() && System.currentTimeMillis() < end) Thread.sleep(5); assertTrue(cond(), "timed out waiting for $what; logs:\n" + logs.takeLast(20).joinToString("\n")) }

    /** Stands in for the app: script actions and default actions after a tap run on "its" thread (here: wherever they arrive). */
    private fun tab(): Tab {
        val t = Tab(platform, HttpClient().also { it.cacheEnabled = false }, object : TabListener {})
        t.javascriptEnabled = true; t.deviceWidth = 412.0; t.deviceHeight = 800.0
        tabs.add(t)
        return t
    }

    /** Every call the app's main thread makes into a tab and its page (MainActivity and PageView), in an order that keeps the tab usable. */
    private fun uiEntryPoints(t: Tab): List<Pair<String, () -> Unit>> {
        val p = t.page
        val el = { id: String -> p.doc.getElementById(id) as Element }
        val opts = PaintOptions(0.0, 0.0, 412.0, 800.0)
        return listOf(
            "read state (url, title, canGoBack, loading, progress, scriptsBusy)" to { t.url; t.title; t.canGoBack; t.canGoForward; t.loading; t.progress; t.scriptsBusy; Unit },
            "page fields (tree, dirty, contentHeight/Width, initialScale, layoutWidth)" to { p.tree; p.dirty; p.contentHeight; p.contentWidth; p.initialScale; p.layoutWidth; Unit },
            "paint the current tree (PageView.onDraw)" to { p.tree?.let { p.paintTree(it, HitGfx(-1.0, -1.0), opts) }; Unit },
            "hit test (tap, long press)" to { p.tree?.let { p.hitTestTree(it, 20.0, 20.0, opts) }; Unit },
            "scroll (Tab.lastScrollY/X -> page scroll events)" to { t.lastScrollY = 120.0; t.lastScrollX = 0.0; t.lastScrollY = 0.0 },
            "scroll an inner box (Page.boxScrolled)" to { val b = el("box"); b.scrollTop = 20.0; p.boxScrolled(b) },
            "viewport change (MainActivity.onViewportChanged)" to { t.deviceWidth = 400.0; p.deviceWidth = 400.0; p.deviceHeight = 700.0; p.dirty = true; p.deviceWidth = 412.0; p.deviceHeight = 800.0 },
            "dark mode" to { t.darkMode = true; p.darkMode = true; p.darkMode = false; t.darkMode = false },
            "visibility (onPause/onResume, tab switch)" to { t.visible = false; t.visible = true },
            "tap on a link with a click listener" to { t.click(el("link")) },
            "tap on plain text" to { t.click(el("text").firstChild) },
            "tap on a text field, edit, focus away" to { t.focus(el("in")); t.setValue(el("in"), "typed"); t.focus(null) },
            "select an option" to { t.selectOption(el("sel"), 1) },
            "relayout / invalidate (editor commit)" to { t.relayout(); t.invalidate() },
            "fragment link (Tab.load of #frag)" to { t.load(t.url.substringBefore('#') + "#frag") },
            "back within the document" to { t.back() },
            "find in page (walks the DOM)" to { var n = 0; p.doc.documentElement?.descendants()?.forEach { n++ }; Unit },
            "long press (link, image, text of the paragraph)" to { el("text").textContent; p.doc.url; Unit },
            "text field overlay and select dialog (Forms)" to { app.palladium.engine.browser.Forms.value(el("in")); app.palladium.engine.browser.Forms.options(el("sel")); Unit },
            "Enter in a field outside a form (Tab.submitFrom)" to { t.submitFrom(el("in")) },
            "new tab with the home page (Tab(), Page.loadHtml on the UI thread)" to { val n = Tab(platform, HttpClient(), object : TabListener {}); n.page.loadHtml("<title>New tab</title><style>p{color:red}</style><p>home", "about:home"); n.close() },
        )
    }
    /** The calls that end or replace what the page is doing: last, in this order. */
    private fun finalEntryPoints(t: Tab): List<Pair<String, () -> Unit>> = listOf(
        "stop page scripts (menu)" to { t.stopScripts() },
        "reload (starts a load)" to { t.reload() },
        "stop loading" to { t.stop() },
        "close the tab" to { t.close() },
    )

    private fun timeAll(calls: List<Pair<String, () -> Unit>>): List<String> {
        val slow = ArrayList<String>()
        for ((name, f) in calls) {
            // a call that waits for the script thread waits every time; one that was merely unlucky (GC, JIT, a busy machine) is fast again
            var best = Long.MAX_VALUE
            for (attempt in 0 until 3) {
                val a = System.nanoTime()
                f()
                best = minOf(best, (System.nanoTime() - a) / 1_000_000)
                if (best <= LIMIT_MS) break
            }
            if (best > LIMIT_MS) slow.add("$name: $best ms")
        }
        return slow
    }

    private fun page(script: String) = """<!doctype html><title>ui</title>
<div id=box style="overflow:auto;height:50px"><div style="height:500px">inner</div></div>
<p id=text>Some text <a id=link href="#frag">a link</a></p><input id=in><select id=sel><option>a<option>b</select>
<div id=list>${(1..300).joinToString("") { "<p class=c$it>Paragraph $it with some words in it.</p>" }}</div><p id=frag>end</p>
<script>
document.getElementById('link').addEventListener('click', function () { window.clicked = (window.clicked || 0) + 1 });
$script
</script>"""

    /** Load [path], call every entry point once while the page is idle (class loading, JIT), then start the script's busy loop and call them all again. */
    private fun checkWhileBusy(path: String, busyScript: String) {
        pages[path] = page("addEventListener('scroll', function () { if (scrollY == 7) window.go = true });" +
            "addEventListener('busy', function () { console.log('busy start'); $busyScript; console.log('busy end') });" +
            "setTimeout(function wait() { if (window.go) dispatchEvent(new Event('busy')); else setTimeout(wait, 20) }, 20)")
        val t = tab()
        t.load(base + path)
        waitFor(what = "load") { !t.loading && t.page.tree != null }
        timeAll(uiEntryPoints(t))
        // the page script starts its loop; we call in while it runs (and holds the page's monitor)
        logs.clear()
        startBusy(t)
        waitFor(what = "busy start") { logs.any { it.contains("busy start") } }
        Thread.sleep(50)
        val slow = timeAll(uiEntryPoints(t)) + timeAll(finalEntryPoints(t))
        val stillBusy = logs.none { it.contains("busy end") }
        assertTrue(slow.isEmpty(), "UI entry points that waited for the page's script:\n" + slow.joinToString("\n"))
        assertTrue(stillBusy || logs.any { it.contains("stopScripts") }, "the script finished before the calls were made: the test proved nothing")
    }

    /** Starts the page's loop from outside: a scroll to y = 7, which the page's scroll listener turns into `window.go`. */
    private fun startBusy(t: Tab) { t.lastScrollY = 7.0 }

    @Test fun aLongScriptCallbackDoesNotBlockTheUi() =
        checkWhileBusy("/loop.html", "var end = Date.now() + 2500; while (Date.now() < end) {}")

    @Test fun layoutThrashingDoesNotBlockTheUi() =
        checkWhileBusy("/thrash.html", "var l = document.getElementById('list'), end = Date.now() + 2500, n = 0; while (Date.now() < end) { l.children[n++ % 300].className += ' x'; l.offsetHeight }")

    /** While a new page's scripts run during its load (and its stylesheet is slow), the shown page stays responsive. */
    @Test fun aLoadingPageDoesNotBlockTheUi() {
        pages["/shown.html"] = page("")
        pages["/next.html"] = "<link rel=stylesheet href=/slow.css><p>next</p><script>var end = Date.now() + 2000; while (Date.now() < end) {}</script>"
        val t = tab()
        t.load("$base/shown.html")
        waitFor(what = "load") { !t.loading && t.page.tree != null }
        timeAll(uiEntryPoints(t))
        t.load("$base/next.html")
        Thread.sleep(100)
        val slow = timeAll(uiEntryPoints(t).filter { !it.first.startsWith("fragment") && !it.first.startsWith("back") }) + timeAll(finalEntryPoints(t))
        assertTrue(slow.isEmpty(), "UI entry points that waited for the loading page:\n" + slow.joinToString("\n"))
    }

    companion object { const val LIMIT_MS = 50L }
}

/** Tests: tap [n] and wait for the outcome (the page's click handlers, then the default action). */
internal fun clickAndWait(t: Tab, n: app.palladium.engine.dom.Node?): Boolean {
    val q = java.util.concurrent.ArrayBlockingQueue<Boolean>(1)
    t.click(n) { q.offer(it) }
    return q.poll(10, java.util.concurrent.TimeUnit.SECONDS) ?: fail("the tap got no answer")
}
