package app.palladium.engine

import app.palladium.engine.browser.Tab
import app.palladium.engine.browser.TabListener
import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Timeout
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

/** window.history and location against a [Tab]: URL changes without loading, popstate/hashchange, and script navigation. */
@Timeout(60)
class HistoryLocationTest {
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
    private val hits = ConcurrentHashMap<String, AtomicInteger>()
    private lateinit var server: HttpServer
    private lateinit var base: String
    private val tabs = ArrayList<Tab>()
    @BeforeTest fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            val n = hits.getOrPut(path) { AtomicInteger() }.incrementAndGet()
            val b = ((if (n > 1) pages["$path#again"] else null) ?: pages[path] ?: "<title>${path.removePrefix("/")}</title>").toByteArray()
            ex.responseHeaders.add("Content-Type", "text/html"); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
        }
        server.start(); base = "http://127.0.0.1:${server.address.port}"
    }
    @AfterTest fun stop() { tabs.forEach { it.close() }; server.stop(0) }

    private val urlChanges = AtomicInteger()
    private fun tab(path: String): Tab {
        val t = Tab(platform, HttpClient().also { it.cacheEnabled = false }, object : TabListener { override fun onUrlChanged(tab: Tab) { urlChanges.incrementAndGet() } })
        t.javascriptEnabled = true; tabs.add(t)
        t.load(base + path); waitFor { !t.loading }
        return t
    }
    private fun waitFor(ms: Long = 5000, cond: () -> Boolean) { val end = System.currentTimeMillis() + ms; while (!cond() && System.currentTimeMillis() < end) Thread.sleep(10); assertTrue(cond(), "timed out; logs:\n" + synchronized(logs) { logs.joinToString("\n") }) }
    private fun title(t: Tab) = t.page.doc.getElementsByTagName("title").firstOrNull()?.textContent ?: ""

    @Test fun pushReplaceAndBackWithPopstate() {
        pages["/a.html"] = "<title>a</title><script>history.replaceState({n: 0}, '', '?r'); history.pushState({n: 1}, '', '/p1'); history.pushState({n: 2}, 'ignored', 'p2#x');" +
            "addEventListener('popstate', function (e) { document.title = 'pop:' + JSON.stringify(e.state) + ':' + location.pathname + location.search + ':' + history.state.n + ':' + history.length + ':' + document.URL.slice(-3) })</script>"
        val t = tab("/a.html")
        assertEquals("$base/p2#x", t.url)
        assertEquals(listOf("$base/a.html?r", "$base/p1", "$base/p2#x"), t.history.map { it.url })
        val p = t.page
        t.back()
        waitFor { title(t).startsWith("pop:") }
        assertEquals("pop:{\"n\":1}:/p1:1:3:/p1", title(t))
        assertSame(p, t.page)   // no reload
        assertEquals("$base/p1", t.url)
        t.back()
        waitFor { title(t).contains(":0:") }
        assertEquals("pop:{\"n\":0}:/a.html?r:0:3:l?r", title(t))
        t.forward(); t.forward()
        waitFor { title(t).contains(":2:") }
        assertEquals(1, hits["/a.html"]!!.get())
        assertTrue(urlChanges.get() >= 6)
    }

    @Test fun pushStateIsSameOriginOnly() {
        pages["/a.html"] = "<title>a</title><script>try { history.pushState(null, '', 'https://elsewhere.test/x') } catch (e) { document.title = e.message.split(':')[0] + ':' + history.length }</script>"
        assertEquals("SecurityError:1", title(tab("/a.html")))
    }

    @Test fun locationAssignmentsNavigateTheTab() {
        pages["/a.html"] = "<title>a</title><script>setTimeout(function () { location.href = 'b.html' }, 10)</script>"
        val t = tab("/a.html")
        waitFor { title(t) == "b.html" && !t.loading }
        assertEquals(listOf("$base/a.html", "$base/b.html"), t.history.map { it.url })

        pages["/c.html"] = "<title>c</title><script>location.replace('/d.html')</script>"   // during the load, as redirect pages do
        val t2 = tab("/c.html")
        waitFor { title(t2) == "d.html" && !t2.loading }
        assertEquals(listOf("$base/d.html"), t2.history.map { it.url })

        pages["/e.html"] = "<title>e</title><script>setTimeout(function () { window.location = '/f.html' }, 10)</script>"
        val t3 = tab("/e.html")
        waitFor { title(t3) == "f.html" && !t3.loading }

        pages["/g.html"] = "<title>g</title><script>setTimeout(function () { location.reload() }, 10)</script>"
        pages["/g.html#again"] = "<title>reloaded</title>"
        val t4 = tab("/g.html")
        assertEquals("reloaded", title(t4))
        assertEquals(listOf("$base/g.html"), t4.history.map { it.url })
    }

    @Test fun settingTheHashFiresHashchangeWithoutLoading() {
        pages["/h.html"] = "<title>h</title><p id=sec>x</p><script>var log = [];" +
            "addEventListener('hashchange', function (e) { log.push(e.oldURL.split('#')[1] + '>' + e.newURL.split('#')[1] + ':' + location.hash); document.title = log.join(',') });" +
            "setTimeout(function () { location.hash = 'sec'; log.push('set:' + location.hash) }, 10)</script>"
        val t = tab("/h.html")
        waitFor { title(t).contains(">sec") }
        assertEquals("set:#sec,undefined>sec:#sec", title(t))
        assertEquals("$base/h.html#sec", t.url)
        assertEquals(2, t.history.size)
        t.back()
        waitFor { title(t).endsWith(":") }
        assertEquals("set:#sec,undefined>sec:#sec,sec>undefined:", title(t))
        assertEquals(1, hits["/h.html"]!!.get())
    }

    @Test fun linksToAFragmentUpdateLocationAndFireHashchange() {
        pages["/l.html"] = "<title>l</title><a id=a href='#two'>go</a><p id=two>2</p><script>addEventListener('hashchange', function () { document.title = location.hash })</script>"
        val t = tab("/l.html")
        assertTrue(clickAndWait(t, t.page.doc.getElementById("a")))
        waitFor { title(t) == "#two" }
        assertEquals("$base/l.html#two", t.url)
    }
}
