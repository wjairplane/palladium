package app.palladium.engine

import app.palladium.engine.browser.Tab
import app.palladium.engine.browser.TabListener
import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Timeout
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*

/** What a live tab does while it loads: when it is first shown, and that fetch/XHR leave the script thread free. */
@Timeout(60)
class LoadOrderTest {
    private val logs = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val platform = object : Platform {
        override val measurer = object : TextMeasurer {
            override fun width(text: String, font: FontSpec): Double = text.length * 8.0
            override fun ascent(font: FontSpec) = 12.0
            override fun descent(font: FontSpec) = 4.0
        }
        override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? = if (bytes.isNotEmpty()) ImageInfo(10.0, 10.0, "img") else null
        override fun log(msg: String) { logs.add(msg) }
    }
    private val servers = ArrayList<HttpServer>()
    @AfterTest fun stop() = servers.forEach { it.stop(0) }

    private fun server(handler: (HttpExchange) -> Unit): String {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.executor = Executors.newCachedThreadPool()
        s.createContext("/") { ex -> try { handler(ex) } finally { ex.close() } }
        s.start(); servers.add(s)
        return "http://127.0.0.1:${s.address.port}"
    }
    private fun HttpExchange.reply(body: String, type: String = "text/html; charset=utf-8") {
        val b = body.toByteArray(); responseHeaders.add("Content-Type", type)
        sendResponseHeaders(200, if (b.isEmpty()) -1 else b.size.toLong()); if (b.isNotEmpty()) responseBody.write(b)
    }

    /** Loads [url] in a live tab; returns the tab and the class of `<html>` at the moment the page was first shown. */
    private fun load(url: String, until: (Tab) -> Boolean): Pair<Tab, String?> {
        var shownClass: String? = null
        val shown = CountDownLatch(1)
        lateinit var tab: Tab
        tab = Tab(platform, HttpClient().also { it.cacheEnabled = false }, object : TabListener {
            override fun onInvalidate(tab: Tab) { if (shown.count > 0 && tab.page.url.startsWith(url.substringBefore('?'))) { shownClass = tab.page.doc.documentElement?.getAttribute("class"); shown.countDown() } }
        })
        tab.javascriptEnabled = true; tab.deviceWidth = 400.0
        tab.load(url)
        assertTrue(shown.await(20, TimeUnit.SECONDS), "shown; log=$logs")
        val end = System.nanoTime() + 20_000_000_000
        while (!until(tab)) { if (System.nanoTime() > end) fail("timed out; title='${tab.page.doc.getElementsByTagName("title").firstOrNull()?.textContent}' log=${logs.takeLast(10)}"); Thread.sleep(10) }
        return tab to shownClass
    }
    private fun title(t: Tab) = t.page.doc.getElementsByTagName("title").firstOrNull()?.textContent ?: ""

    @Test fun rotationWhileWaitingForAResponseReachesTheIncomingPage() {
        val requested = CountDownLatch(1)
        val respond = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val tab = Tab(platform, HttpClient(), object : TabListener {
            override fun onLoadFinished(tab: Tab) { finished.countDown() }
        })
        try {
            tab.javascriptEnabled = true
            tab.updateViewport(411.0, 785.0)
            tab.load("about:rotation", localHtml = {
                requested.countDown()
                check(respond.await(5, TimeUnit.SECONDS))
                """<!doctype html><meta name=viewport content="width=device-width">
                    <title></title><script>document.title = innerWidth + 'x' + innerHeight</script><p>text</p>"""
            })
            assertTrue(requested.await(5, TimeUnit.SECONDS))
            tab.updateViewport(785.0, 411.0)
            respond.countDown()
            assertTrue(finished.await(5, TimeUnit.SECONDS), "load finished; log=$logs")
            assertEquals("785x411", title(tab), "the first script also reads the rotated viewport")
            val env = assertNotNull(tab.page.tree).engine.env
            assertEquals(785.0, env.vw)
            assertEquals(411.0, env.vh)
        } finally {
            respond.countDown()
            tab.close()
        }
    }

    @Test fun shownAfterHeadScriptsAndBeforeBodyScripts() {
        val base = server { ex ->
            when (ex.requestURI.path) {
                "/slow.js" -> { Thread.sleep(400); ex.reply("document.title += 'B'", "text/javascript") }
                else -> ex.reply("""<!doctype html><html class="nojs"><head><title></title>
<script>document.documentElement.className = 'js'; document.title = 'H'</script></head>
<body><p>text</p><script src="/slow.js"></script></body></html>""")
            }
        }
        val (tab, cls) = load("$base/") { title(it) == "HB" && !it.loading }
        assertEquals("js", cls, "the first showing already has what the head script did")
        tab.close()
    }

    @Test fun fetchAndXhrDoNotBlockTheScriptThread() {
        val base = server { ex ->
            when (ex.requestURI.path) {
                "/slow" -> { Thread.sleep(600); ex.reply("""{"v":1}""", "application/json") }
                else -> ex.reply("""<!doctype html><html><head><title></title></head><body><script>
var order = [];
fetch('/slow').then(function (r) { return r.json() }).then(function (j) { order.push('fetch' + j.v); done() });
var x = new XMLHttpRequest(); x.open('GET', '/slow'); x.onload = function () { order.push('xhr' + x.status); done() }; x.send();
setTimeout(function () { order.push('timer') }, 50);
function done() { if (order.length == 3) document.title = order.join(',') }
</script></body></html>""")
            }
        }
        val (tab, _) = load("$base/") { title(it).split(',').size == 3 }
        val parts = title(tab).split(',')
        assertEquals("timer", parts[0], "the timer ran while both requests were on the network: ${title(tab)}")
        assertEquals(setOf("fetch1", "xhr200"), parts.drop(1).toSet())
        tab.close()
    }

    @Test fun pageWithoutScriptsIsShownBeforeItsImages() {
        val imageGo = CountDownLatch(1)
        val base = server { ex ->
            when (ex.requestURI.path) {
                "/a.png" -> { imageGo.await(10, TimeUnit.SECONDS); ex.sendResponseHeaders(200, 3); ex.responseBody.write(byteArrayOf(1, 2, 3)) }
                else -> ex.reply("""<!doctype html><html class="plain"><head><title>t</title></head><body><p>text</p><img src="/a.png" width="40" height="20"></body></html>""")
            }
        }
        val shown = CountDownLatch(1)
        val tab = Tab(platform, HttpClient().also { it.cacheEnabled = false }, object : TabListener {
            override fun onInvalidate(tab: Tab) { if (tab.page.doc.documentElement?.getAttribute("class") == "plain") shown.countDown() }
        })
        tab.deviceWidth = 400.0
        tab.load("$base/")
        assertTrue(shown.await(10, TimeUnit.SECONDS), "shown while the image is still loading")
        assertTrue(tab.loading)
        val box = tab.page.tree!!.boxes[tab.page.doc.getElementsByTagName("img").first()]!!
        assertEquals(20.0, box.h, "an image not loaded yet keeps the size its attributes give")
        imageGo.countDown()
        val end = System.nanoTime() + 10_000_000_000
        while (tab.loading) { assertTrue(System.nanoTime() < end); Thread.sleep(10) }
        tab.close()
    }

    @Test fun linkedStylesheetsAreFetchedOnceThoughPreloaded() {
        val hits = java.util.concurrent.atomic.AtomicInteger()
        val base = server { ex ->
            if (ex.requestURI.path == "/s.css") { hits.incrementAndGet(); ex.reply("p { margin-left: 33px }", "text/css") }
            else ex.reply("""<!doctype html><html><head><link rel="stylesheet" href="/s.css?a=1&amp;b=2"><link rel=alternate href="/x.css"></head><body><p>x</p></body></html>""")
        }
        val p = Page(platform, HttpClient().also { it.cacheEnabled = false })
        p.load("$base/")
        val t = p.layout()
        assertEquals(1, hits.get())
        assertEquals(33.0, t.boxes[p.doc.getElementsByTagName("p").first()]!!.x)
        p.shutdown()
    }

    /** A page without scripts shown before its images: one layout in all when the images match the space kept for them, two when not. */
    @Test fun earlyTreeIsKeptWhenArrivingImagesFitIt() {
        for ((attrs, kept) in listOf("width=10 height=10" to true, "" to false)) {
            val go = CountDownLatch(1)
            val base = server { ex ->
                when (ex.requestURI.path) {
                    "/a.png" -> { go.await(10, TimeUnit.SECONDS); ex.sendResponseHeaders(200, 3); ex.responseBody.write(byteArrayOf(1, 2, 3)) }
                    else -> ex.reply("""<!doctype html><html><head><title>t</title></head><body><p>text</p><img src="/a.png" $attrs><p>after</p></body></html>""")
                }
            }
            var early: app.palladium.engine.layout.RenderTree? = null
            val shown = CountDownLatch(1)
            val tab = Tab(platform, HttpClient().also { it.cacheEnabled = false }, object : TabListener {
                override fun onInvalidate(tab: Tab) { if (shown.count > 0 && tab.page.url.startsWith(base)) { early = tab.page.tree; shown.countDown() } }
            })
            tab.deviceWidth = 400.0
            tab.load("$base/")
            assertTrue(shown.await(10, TimeUnit.SECONDS))
            go.countDown()
            val end = System.nanoTime() + 10_000_000_000
            while (tab.loading) { assertTrue(System.nanoTime() < end); Thread.sleep(10) }
            val t = tab.page.tree!!
            assertEquals(kept, t === early, "attrs '$attrs'")
            assertEquals(10.0, t.boxes[tab.page.doc.getElementsByTagName("img").first()]!!.h)
            tab.close()
        }
    }
}
