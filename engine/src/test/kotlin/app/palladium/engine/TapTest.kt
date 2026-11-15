package app.palladium.engine

import app.palladium.engine.browser.Tab
import app.palladium.engine.browser.TabListener
import app.palladium.engine.dom.Element
import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Timeout
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.*

/**
 * A tap is never lost: its default action (here, following a link) happens unless a click handler called preventDefault,
 * however busy the page's script thread or its layout is. Each test taps a link to /next.html in a live tab and watches for the load.
 */
@Timeout(60)
class TapTest {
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
    private val delays = ConcurrentHashMap<String, Long>()
    private lateinit var server: HttpServer
    private lateinit var base: String
    private val tabs = ArrayList<Tab>()
    private val loads = LinkedBlockingQueue<String>()

    @BeforeTest fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = java.util.concurrent.Executors.newCachedThreadPool()
        server.createContext("/") { ex ->
            delays[ex.requestURI.path]?.let { Thread.sleep(it) }
            val b = (pages[ex.requestURI.path] ?: "<title>${ex.requestURI.path.removePrefix("/")}</title>").toByteArray()
            ex.responseHeaders.add("Content-Type", "text/html"); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
        }
        server.start(); base = "http://127.0.0.1:${server.address.port}"
    }
    @AfterTest fun stop() { tabs.forEach { it.close() }; server.stop(0) }

    private fun waitFor(ms: Long = 10000, what: String = "", cond: () -> Boolean) { val end = System.currentTimeMillis() + ms; while (!cond() && System.currentTimeMillis() < end) Thread.sleep(5); assertTrue(cond(), "timed out waiting for $what; logs:\n" + logs.takeLast(20).joinToString("\n")) }

    /** A live tab showing a page with a link to /next.html and [script]; actions the page asks for run where they arrive. */
    private fun open(script: String, linkAttrs: String = ""): Tab {
        pages["/start.html"] = "<!doctype html><title>start</title><p>Text <a id=link href=/next.html $linkAttrs>next page</a></p><div id=box>box</div><script>addEventListener('scroll', function () { if (scrollY == 7) { console.log('busy start'); var end = Date.now() + 3000; while (Date.now() < end) {} } });$script</script>"
        val t = Tab(platform, HttpClient().also { it.cacheEnabled = false }, object : TabListener {
            override fun onLoadStarted(tab: Tab, url: String) { loads.add(url.substringAfterLast('/')) }
        })
        t.javascriptEnabled = true; t.deviceWidth = 412.0; t.deviceHeight = 800.0
        tabs.add(t)
        t.load("$base/start.html")
        waitFor(what = "load") { !t.loading && t.page.tree != null }
        loads.clear()
        return t
    }

    private fun link(t: Tab) = t.page.doc.getElementById("link") as Element

    /** Taps the link; returns how long until the tab started loading /next.html, or null if it didn't within [ms]. */
    private fun tapAndTimeLoad(t: Tab, ms: Long = 6000): Long? {
        val a = System.nanoTime()
        t.click(link(t).firstChild)
        val u = loads.poll(ms, TimeUnit.MILLISECONDS) ?: return null
        assertEquals("next.html", u)
        return (System.nanoTime() - a) / 1_000_000
    }

    /** Starts a 3 s loop on the page's script thread: a scroll to y = 7, which the page's scroll listener (from [open]) turns into the loop. */
    private fun busyScriptThread(t: Tab) { t.lastScrollY = 7.0; waitFor(what = "busy start") { logs.toList().any { it.contains("busy start") } } }

    @Test fun aTapWhileTheScriptThreadIsBusyStillFollowsTheLink() {
        val t = open("document.getElementById('link').addEventListener('click', function () { window.handled = true })")
        busyScriptThread(t)
        val ms = tapAndTimeLoad(t)
        assertNotNull(ms, "the tap was lost; logs=${logs.takeLast(5)}")
        assertTrue(ms < 1500, "the link waited $ms ms for a busy script thread")
        assertTrue(logs.toList().any { it.contains("click handled without them") })
        waitFor(what = "tap line") { logs.toList().any { it.startsWith("tap:") } }
        assertTrue(logs.toList().any { it.startsWith("tap:") && it.contains("handlers: skipped (script thread busy 300 ms)") && it.contains("default: navigate $base/next.html") }, logs.toString())
    }

    @Test fun theTapLineShowsAFragmentOnlyHref() {
        val t = open("")
        t.page.doc.getElementById("link")!!.setAttribute("href", "#cite_note-1")
        logs.clear()
        t.click(link(t).firstChild, "(1,2)")
        waitFor(what = "tap line") { logs.toList().any { it.startsWith("tap:") } }
        assertTrue(logs.toList().first { it.startsWith("tap:") }.contains("<a id=link href=#cite_note-1>"), logs.toString())
    }

    /** The log says what each tap hit, what the handlers did and what the default action was. */
    @Test fun everyTapWritesOneLineSayingWhatHappened() {
        val t = open("document.getElementById('link').addEventListener('click', function () { window.handled = true })")
        // the tab clears `loading` just before it logs the load line, so the line may arrive a moment after open() returns
        waitFor(what = "the load line naming the page") { logs.toList().any { it.startsWith("load:") && it.contains(", url $base/start.html") } }
        t.click(link(t).firstChild, "(10,20)")
        waitFor(what = "tap line") { logs.toList().any { it.startsWith("tap:") } }
        val l = logs.toList().first { it.startsWith("tap:") }
        assertTrue(l.startsWith("tap: (10,20) → <a id=link href=$base/next.html>") || l.startsWith("tap: (10,20) → <a id=link href=/next.html>") || l.contains("href=$base/next.html"), l)
        assertTrue(l.contains("| handlers: ran ") && l.contains("not prevented") && l.contains("| default: navigate $base/next.html"), l)
        logs.clear()
        t.click(t.page.doc.getElementById("box"))
        waitFor(what = "second tap line") { logs.toList().any { it.startsWith("tap:") } }
        val b = logs.toList().first { it.startsWith("tap:") }
        assertTrue(b.contains("→ <div id=box") && b.contains("static") && b.contains("default: nothing (no link or control)"), b)
        logs.clear()
        t.click(null, "(1,1)")
        waitFor(what = "no element line") { logs.toList().any { it.startsWith("tap:") } }
        assertTrue(logs.toList().first { it.startsWith("tap:") }.startsWith("tap: (1,1) → no element | handlers: none (no element)"), logs.toString())
    }

    /** What happened on the phone: the script thread took the tap but the page was held by a 1-2 s layout, and the default action was dropped. */
    @Test fun aTapWhileALayoutHoldsThePageStillFollowsTheLink() {
        val t = open("document.getElementById('link').addEventListener('click', function () { window.handled = true })")
        val p = t.page
        val held = java.util.concurrent.CountDownLatch(1)
        Thread { synchronized(p) { held.countDown(); Thread.sleep(2500) } }.start()
        held.await()
        val ms = tapAndTimeLoad(t)
        assertNotNull(ms, "the tap was lost; logs=${logs.takeLast(5)}")
        assertTrue(ms < 1500, "the link waited $ms ms for the layout")
    }

    @Test fun preventDefaultKeepsThePage() {
        val t = open("document.getElementById('link').addEventListener('click', function (e) { e.preventDefault(); document.title = 'handled' })")
        val q = LinkedBlockingQueue<Boolean>()
        t.click(link(t)) { q.add(it) }
        assertEquals(true, q.poll(5, TimeUnit.SECONDS))
        assertNull(loads.poll(1500, TimeUnit.MILLISECONDS), "a prevented tap navigated")
        assertTrue(logs.toList().any { it.startsWith("tap:") && it.contains("preventDefault") && it.contains("default: none (preventDefault)") }, logs.toString())
        waitFor(what = "handler") { t.page.doc.getElementsByTagName("title").firstOrNull()?.textContent == "handled" }
    }

    @Test fun aHandlerThatThrowsDoesNotCancelTheLink() {
        val t = open("document.getElementById('link').addEventListener('click', function () { null.x })")
        val ms = tapAndTimeLoad(t)
        assertNotNull(ms, "the tap was lost; logs=${logs.takeLast(5)}")
        assertTrue(ms < 1000, "took $ms ms")
    }

    @Test fun aHandlerThatRunsForSecondsIsStoppedAndTheLinkFollowed() {
        val t = open("document.getElementById('link').addEventListener('click', function () { var end = Date.now() + 3000; while (Date.now() < end) {} })")
        val ms = tapAndTimeLoad(t)
        assertNotNull(ms, "the tap was lost; logs=${logs.takeLast(5)}")
        assertTrue(ms in 900..2500, "a 3 s handler should be stopped by the 1 s click budget, then the link followed: $ms ms")
    }

    @Test fun aLongHandlerThatPreventedDefaultStillKeepsThePage() {
        val t = open("document.getElementById('link').addEventListener('click', function (e) { e.preventDefault(); var end = Date.now() + 3000; while (Date.now() < end) {} })")
        val q = LinkedBlockingQueue<Boolean>()
        t.click(link(t)) { q.add(it) }
        assertEquals(true, q.poll(5, TimeUnit.SECONDS))
        assertNull(loads.poll(1000, TimeUnit.MILLISECONDS))
    }

    /** The answer comes when the handler ends, not after the observer checks and timers that its DOM change starts. */
    @Test fun slowWorkAfterTheHandlerDoesNotDelayTheLink() {
        val t = open("var box = document.getElementById('box');" +
            "new ResizeObserver(function () { var end = Date.now() + 2500; while (Date.now() < end) {} }).observe(box);" +
            "document.getElementById('link').addEventListener('click', function () { box.style.width = '100px'; setTimeout(function () { var end = Date.now() + 2500; while (Date.now() < end) {} }, 0) })")
        Thread.sleep(3000)   // the observer's first report
        val ms = tapAndTimeLoad(t)
        assertNotNull(ms, "the tap was lost; logs=${logs.takeLast(5)}")
        assertTrue(ms < 1000, "the link waited $ms ms for work queued after the handler")
    }

    /** A tap while the page is still loading (a slow script and an image are on their way, and the page is already shown) follows the link. */
    @Test fun aTapDuringTheLoadFollowsTheLink() {
        pages["/start.html"] = "<!doctype html><title>start</title><p>Text <a id=link href=/next.html>next page</a></p><img src=/slow.png><script src=/slow.js async></script>"
        delays["/slow.png"] = 4000; delays["/slow.js"] = 4000
        pages["/slow.js"] = "document.getElementById('link').addEventListener('click', function () { window.handled = true })"
        val t = Tab(platform, HttpClient().also { it.cacheEnabled = false }, object : TabListener {
            override fun onLoadStarted(tab: Tab, url: String) { loads.add(url.substringAfterLast('/')) }
        })
        t.javascriptEnabled = true; t.deviceWidth = 412.0; t.deviceHeight = 800.0
        tabs.add(t)
        t.load("$base/start.html")
        assertEquals("start.html", loads.poll(5, TimeUnit.SECONDS))
        waitFor(what = "page shown") { t.page.tree != null }
        assertTrue(t.loading, "the load should still be going")
        t.click(link(t).firstChild)
        assertEquals("next.html", loads.poll(3, TimeUnit.SECONDS), "the tap during the load was lost; logs=${logs.takeLast(5)}")
    }

    /** A tap navigates while the page's own scripts keep running; a late request from the old page doesn't take the tab back. */
    @Test fun navigationWhileTheOldPagesScriptsRun() {
        pages["/next.html"] = "<title>next</title><p>next"
        val t = open("setInterval(function () { var end = Date.now() + 400; while (Date.now() < end) {} }, 10);" +
            "document.getElementById('link').addEventListener('click', function () { setTimeout(function () { location.href = '/elsewhere.html' }, 600) })")
        val ms = tapAndTimeLoad(t)
        assertNotNull(ms, "the tap was lost; logs=${logs.takeLast(5)}")
        waitFor(what = "next page") { !t.loading && t.page.title == "next" }
        assertNull(loads.poll(1500, TimeUnit.MILLISECONDS), "the old page's script navigated the tab after it moved on")
        assertEquals("next", t.page.title)
    }
}
