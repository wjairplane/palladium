package app.palladium.engine

import app.palladium.engine.dom.Element
import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import app.palladium.engine.paint.PaintOptions
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.*

/**
 * Real browsing contexts for `<iframe>`: each frame has its own document, script realm and layout, on the page's one script thread; windows
 * talk through `parent`, `top`, `frames`, `contentWindow` and `postMessage`, with the same-origin rules.
 */
class IframeTest {
    private val logs = ArrayList<String>()
    private val platform = object : Platform {
        override val measurer = object : TextMeasurer {
            override fun width(text: String, font: FontSpec): Double = text.length * 8.0
            override fun ascent(font: FontSpec) = 12.0
            override fun descent(font: FontSpec) = 4.0
        }
        override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? = null
        override fun log(msg: String) { synchronized(logs) { logs.add(msg) } }
    }
    private val pages = ConcurrentHashMap<String, String>()
    private val headers = ConcurrentHashMap<String, Map<String, String>>()
    private lateinit var server: HttpServer
    private lateinit var other: HttpServer
    /** Same server, same origin as the pages' own. */
    private lateinit var base: String
    /** A second server: another origin. */
    private lateinit var cross: String
    private val opened = ArrayList<Page>()

    private fun serve(s: HttpServer) {
        s.executor = java.util.concurrent.Executors.newCachedThreadPool()
        s.createContext("/") { ex ->
            val b = (pages[ex.requestURI.path] ?: "<title>${ex.requestURI.path.removePrefix("/")}</title>").toByteArray()
            ex.responseHeaders.add("Content-Type", if (ex.requestURI.path.endsWith(".js")) "text/javascript" else "text/html")
            headers[ex.requestURI.path]?.forEach { (k, v) -> ex.responseHeaders.add(k, v) }
            ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
        }
        s.start()
    }
    @BeforeTest fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0); serve(server); base = "http://127.0.0.1:${server.address.port}"
        other = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0); serve(other); cross = "http://127.0.0.1:${other.address.port}"
    }
    @AfterTest fun stop() { opened.forEach { it.release() }; server.stop(0); other.stop(0) }

    private fun open(path: String, w: Double = 400.0, h: Double = 800.0): Page {
        val p = Page(platform, HttpClient().also { it.cacheEnabled = false })
        p.javascriptEnabled = true; p.deviceWidth = w; p.deviceHeight = h
        opened.add(p)
        p.load("$base$path")
        p.layout()
        return p
    }
    /** Runs [code] in [p]'s own window and returns what it assigned to `out` (a string). */
    private fun eval(p: Page, code: String): String {
        val key = "r" + System.nanoTime()
        p.evalHarness("try { var out = ''; $code; document.documentElement.setAttribute('$key', String(out)); } catch (e) { document.documentElement.setAttribute('$key', 'ERR ' + e.name + ': ' + e.message); }")
        return p.doc.documentElement!!.getAttribute(key) ?: "(no answer) " + synchronized(logs) { logs.takeLast(5) }
    }
    private fun frame(p: Page, i: Int = 0): Page = p.frames[i]!!.page!!

    @Test fun sameOriginFrameHasItsOwnDocumentAndRealm() {
        pages["/main"] = "<!doctype html><title>main</title><body><iframe id=f src=/child></iframe><script>var mainVar = 1;</script>"
        pages["/child"] = "<!doctype html><title>child</title><body><p id=p>hello</p><script>var childVar = 2; document.title = 'child ' + (window.parent !== window) + ' ' + (window.top === window.parent) + ' ' + (typeof mainVar);</script>"
        val p = open("/main")
        assertEquals(1, p.frames.size)
        assertEquals("child true true undefined", frame(p).doc.title ?: frame(p).title)
        assertEquals("child 2 hello", eval(p, "var w = document.getElementById('f').contentWindow; var d = document.getElementById('f').contentDocument; out = d.title.split(' ')[0] + ' ' + w.childVar + ' ' + d.getElementById('p').textContent"))
        assertEquals("1 true", eval(p, "var w = document.getElementById('f').contentWindow; out = w.parent.mainVar + ' ' + (w.parent === window)"))
    }
}
