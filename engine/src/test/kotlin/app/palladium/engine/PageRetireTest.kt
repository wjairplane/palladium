package app.palladium.engine

import app.palladium.engine.browser.Tab
import app.palladium.engine.browser.TabListener
import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Timeout
import java.lang.ref.WeakReference
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.*

/**
 * The page a tab is leaving gives up its script heap before the next page starts to run (NYT's realm, modules and timers stayed alive
 * through the whole BBC load, 17 s busy script included), yet stays on screen until the new page replaces it.
 */
@Timeout(120)
class PageRetireTest {
    private val logs = java.util.concurrent.CopyOnWriteArrayList<String>()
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
    private val served = ConcurrentHashMap<String, AtomicLong>()
    private lateinit var server: HttpServer
    private lateinit var base: String
    private val tabs = ArrayList<Tab>()
    @BeforeTest fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val b = (pages[ex.requestURI.path] ?: "<title>x</title>").toByteArray()
            served.getOrPut(ex.requestURI.path) { AtomicLong() }.set(System.currentTimeMillis())
            ex.responseHeaders.add("Content-Type", if (ex.requestURI.path.endsWith(".js")) "text/javascript" else "text/html"); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
        }
        server.start(); base = "http://127.0.0.1:${server.address.port}"
    }
    @AfterTest fun stop() { tabs.forEach { it.close() }; server.stop(0) }

    private fun waitFor(ms: Long = 20_000, what: String = "", cond: () -> Boolean) { val end = System.currentTimeMillis() + ms; while (!cond() && System.currentTimeMillis() < end) Thread.sleep(10); assertTrue(cond(), "timed out $what; logs:\n" + synchronized(logs) { logs.joinToString("\n") }) }
    private fun realmOf(p: Page): WeakReference<Any>? {
        val sr = p.javaClass.getDeclaredField("scripts").also { it.isAccessible = true }.get(p) ?: return null
        val r = sr.javaClass.getDeclaredField("realm").also { it.isAccessible = true }.get(sr) ?: return null
        return WeakReference(r)
    }
    private fun collected(r: WeakReference<Any>): Boolean { System.gc(); return r.get() == null }

    private fun siteA(busyOnLeave: Boolean) {
        pages["/a"] = """<!doctype html><title>A</title><style>p{color:red}</style><body><p id=a>page A</p><my-a></my-a><script>
            window.big = new Array(200000).fill('x').map(function (s, i) { return s + i });
            class MyA extends HTMLElement { constructor() { super(); var r = this.attachShadow({mode: 'open' });
                var sh = new CSSStyleSheet(); sh.replaceSync('p { color: green }'); r.adoptedStyleSheets = [sh]; r.innerHTML = '<p>shadow</p>' } }
            customElements.define('my-a', MyA);
            document.body.addEventListener('click', function () { window.big.length });
            new MutationObserver(function () { window.big.length }).observe(document.body, { childList: true });
            setInterval(function () { document.getElementById('a').setAttribute('data-n', String(window.big.length)) }, 25);
            ${if (busyOnLeave) "setTimeout(function () { var t = Date.now(); while (Date.now() - t < 12000) {} }, 300)" else ""}
        </script>"""
    }
    private fun siteB(busyMs: Int) { pages["/b"] = "<!doctype html><title>B</title><body><p>page B</p><script>var t = Date.now(); while (Date.now() - t < $busyMs) {}</script>" }

    private fun run(busyOnLeave: Boolean) {
        siteA(busyOnLeave); siteB(6000)
        val loaded = java.util.concurrent.atomic.AtomicInteger()
        val t = Tab(platform, HttpClient().also { it.cacheEnabled = false }, object : TabListener { override fun onLoadFinished(tab: Tab) { loaded.incrementAndGet() } })
        t.javascriptEnabled = true; tabs.add(t)
        t.load("$base/a"); waitFor(what = "A loaded") { loaded.get() == 1 }
        val a = t.page
        val realm = realmOf(a)!!
        assertFalse(collected(realm), "the page's realm is alive while it is shown")
        if (busyOnLeave) Thread.sleep(800)   // its 12 s task is running now
        t.load("$base/b")
        // B's document has arrived: from here on A must free its script heap while B's own script (6 s of work) runs
        waitFor(what = "B served") { served["/b"] != null }
        val start = System.currentTimeMillis()
        waitFor(5000, "A's realm released while B loads") { collected(realm) }
        assertTrue(t.loading, "B's 6 s script is still running: A's heap went before B finished (took ${System.currentTimeMillis() - start} ms)")
        // A is still what is shown until B replaces it (its document and render tree stay), but its scripts are over
        if (t.page === a) assertNotNull(a.tree, "still shown: its render tree is kept")   // (B's first showing, 1 s after its document, releases it for good)
        assertEquals("page A", a.doc.getElementById("a")?.textContent)
        assertTrue(a.detached.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertNull(a.doc.getElementById("a")?.userData, "the DOM keeps no script wrapper")
        assertFalse(a.scriptsBusy)
        waitFor(what = "B loaded") { loaded.get() == 2 }
        assertEquals("page B", t.page.doc.getElementsByTagName("p").first().textContent)
    }

    @Test fun leavingPageFreesItsScriptHeapWhileTheNextPageLoads() = run(busyOnLeave = false)

    @Test fun aLongTaskOnTheLeavingPageDoesNotKeepItAlive() = run(busyOnLeave = true)

    @Test fun aFailedRequestLeavesTheShownPageRunning() {
        siteA(false)
        val loaded = java.util.concurrent.atomic.AtomicInteger(); val failed = java.util.concurrent.atomic.AtomicInteger()
        val t = Tab(platform, HttpClient().also { it.cacheEnabled = false }, object : TabListener {
            override fun onLoadFinished(tab: Tab) { loaded.incrementAndGet() }
            override fun onLoadFailed(tab: Tab, url: String, error: String) { failed.incrementAndGet() }
        })
        t.javascriptEnabled = true; tabs.add(t)
        t.load("$base/a"); waitFor(what = "A loaded") { loaded.get() == 1 }
        val a = t.page; val realm = realmOf(a)!!
        t.load("http://127.0.0.1:1/nothing")   // connection refused: no page to replace it
        waitFor(what = "the load failed") { failed.get() == 1 }
        // the error page replaced A; A was released with it (its scripts are not left running unseen)
        assertNotSame(a, t.page)
        waitFor(5000, "A collected") { collected(realm) }
    }

    /**
     * Garbage is not freed until something collects it (ART: until the heap fills; here the test never calls System.gc itself): leaving a
     * page must ask for one, or the next page loads on top of the old page's heap and the memory guard reacts to it (NYT -> BBC: low 253 MB).
     */
    @Test fun leavingAPageCollectsItsGarbageWithoutHelp() {
        siteA(false); siteB(6000)
        Memory.resetForTests(); Memory.gcCooldownMs = 0   // the tab's first blank page is retired too: no cooldown from its collection
        val saved = Memory.collectAfterRetireMb; Memory.collectAfterRetireMb = 0
        try {
            val loaded = java.util.concurrent.atomic.AtomicInteger()
            val t = Tab(platform, HttpClient().also { it.cacheEnabled = false }, object : TabListener { override fun onLoadFinished(tab: Tab) { loaded.incrementAndGet() } })
            t.javascriptEnabled = true; tabs.add(t)
            t.load("$base/a"); waitFor(what = "A loaded") { loaded.get() == 1 }
            val realm = realmOf(t.page)!!
            val before = Memory.collections
            t.load("$base/b")
            waitFor(what = "B served") { served["/b"] != null }
            waitFor(5000, "A's realm freed by a collection the engine asked for (no System.gc from the test)") { realm.get() == null }
            assertTrue(Memory.collections > before, "retire asked for a collection")
            assertTrue(t.loading, "B's own script was still running")
            waitFor(what = "B loaded") { loaded.get() == 2 }
            assertFalse(logs.any { it.contains("caches dropped") }, "the guard had nothing to relieve")
        } finally { Memory.collectAfterRetireMb = saved }
    }
}
