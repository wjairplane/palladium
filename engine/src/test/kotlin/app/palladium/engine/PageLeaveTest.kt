package app.palladium.engine

import app.palladium.engine.browser.Tab
import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.net.Response
import app.palladium.engine.page.*
import org.junit.jupiter.api.Timeout
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.*

/**
 * Leaving a page that has frames (BBC: ten ad frames): at most one explicit GC (each of the ten used to ask for two, 57 blocking GCs and 19 s
 * on the phone), and every frame's scripts stop when the navigation starts, also the frames that are still loading.
 */
@Timeout(120)
class PageLeaveTest {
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
    private val files = ConcurrentHashMap<String, String>()
    @Volatile private var hung = 0
    private var savedMb = 0L

    @BeforeTest fun start() { Memory.resetForTests(); savedMb = Memory.collectAfterRetireMb; Memory.collectAfterRetireMb = 0; Memory.gcCooldownMs = 0 }
    @AfterTest fun stop() { Memory.collectAfterRetireMb = savedMb; Memory.resetForTests() }

    private fun tab(): Tab {
        val http = HttpClient()
        http.replay = { req ->
            if (req.url.endsWith("/never.js")) { hung++; try { Thread.sleep(600_000) } catch (e: InterruptedException) { throw java.io.InterruptedIOException("cancelled") }; null }
            else files[req.url]?.let { Response(req.url, 200, mapOf("content-type" to listOf(if (req.url.endsWith(".js")) "text/javascript" else "text/html")), it.toByteArray()) } ?: throw java.io.IOException("404 ${req.url}")
        }
        return Tab(platform, http).also { it.javascriptEnabled = true }
    }
    private fun settle(t: Tab) { val end = System.currentTimeMillis() + 30_000; while ((t.loading || t.page.doc.body == null) && System.currentTimeMillis() < end) Thread.sleep(10) }
    private fun until(ms: Long = 10_000, c: () -> Boolean): Boolean { val end = System.currentTimeMillis() + ms; while (!c() && System.currentTimeMillis() < end) Thread.sleep(20); return c() }

    @Test fun leavingAPageWithManyFramesAsksForOneCollectionAndStopsEveryFrame() {
        val n = 8
        files["https://many.test/"] = "<!doctype html><title>many</title><body>" + (0 until n).joinToString("") { """<iframe src="https://ad$it.test/f.html" width=50 height=50></iframe>""" } + "<iframe src=\"https://many.test/outer.html\"></iframe><script>setInterval(function(){}, 50)</script>"
        files["https://many.test/outer.html"] = "<!doctype html><body><iframe src=\"https://many.test/inner.html\"></iframe><script>setInterval(function(){}, 50)</script>"
        files["https://many.test/inner.html"] = "<!doctype html><body><script>setInterval(function(){}, 50)</script>"
        for (i in 0 until n) files["https://ad$i.test/f.html"] = "<!doctype html><body><script>setInterval(function(){}, 50)</script>"
        files["https://plain.test/"] = "<!doctype html><title>plain</title><body><p>plain</p>"
        val t = tab()
        try {
            t.load("https://many.test/"); settle(t)
            assertTrue(until { t.page.frames.allContexts().size >= n + 2 && t.page.frames.allContexts().all { it.page != null } }, "frames did not load: ${t.page.frames.allContexts().size}")
            Thread.sleep(300)
            val old = t.page
            val before = Memory.explicitGcs
            logs.clear()
            t.load("https://plain.test/"); settle(t)
            assertTrue(old.detached.await(10, java.util.concurrent.TimeUnit.SECONDS))
            Thread.sleep(1500)   // the release threads of the page and of every frame have run
            val gcs = Memory.explicitGcs - before
            assertEquals(1, gcs, "leaving a page with ${n + 2} frames asks for exactly one explicit collection")
            val stopped = logs.count { it.startsWith("[frame") && it.contains("scripts: stopped (navigating away)") }
            assertEquals(n + 2, stopped, "every frame's scripts stop on leaving: " + logs.filter { it.contains("stopped") })
        } finally { t.close() }
    }

    /** A frame that is still loading (a script it waits for never answers) is stopped with the page, not when its load ends. */
    @Test fun aFrameStillLoadingIsStoppedWhenTheNavigationStarts() {
        files["https://slowframe.test/"] = "<!doctype html><title>slow</title><body><iframe src=\"https://ad.test/f.html\" width=50 height=50></iframe>"
        files["https://ad.test/f.html"] = "<!doctype html><body><script>setInterval(function(){}, 50)</script><script src=\"/never.js\"></script>"
        files["https://plain.test/"] = "<!doctype html><title>plain</title><body><p>plain</p>"
        val t = tab()
        try {
            t.load("https://slowframe.test/")
            assertTrue(until { hung > 0 }, "the frame's script was never requested: $logs")
            Thread.sleep(200)
            logs.clear()
            t.load("https://plain.test/")
            assertTrue(until(3000) { logs.any { it.startsWith("[frame") && it.contains("scripts: stopped") } }, "the loading frame's scripts kept running: $logs")
        } finally { t.close() }
    }
}
