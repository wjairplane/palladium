package app.palladium.engine

import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.net.Request
import app.palladium.engine.page.*
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Timeout
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.*

/** Leaving a page cancels its downloads: that is not an error to log, leaves no partial entry in the cache and does not break what shares the connection. */
@Timeout(60)
class CancelledFetchTest {
    private val logs = java.util.Collections.synchronizedList(ArrayList<String>())
    private val platform = object : Platform {
        override val measurer = object : TextMeasurer { override fun width(text: String, font: FontSpec) = text.length * 8.0; override fun ascent(font: FontSpec) = 12.0; override fun descent(font: FontSpec) = 4.0 }
        override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? = ImageInfo(10.0, 10.0, Any())
        override fun log(msg: String) { logs.add(msg) }
    }
    private lateinit var server: HttpServer
    private lateinit var base: String
    private val started = CountDownLatch(2)
    private val release = CountDownLatch(1)

    @BeforeTest fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = java.util.concurrent.Executors.newCachedThreadPool()
        // the image announces 1000 bytes, sends 10 and waits: a download in flight (or, after release, a cut one)
        server.createContext("/slow.png") { ex ->
            ex.responseHeaders.add("Content-Type", "image/png"); ex.responseHeaders.add("Cache-Control", "max-age=3600")
            ex.sendResponseHeaders(200, 1000)
            ex.responseBody.write(ByteArray(10)); ex.responseBody.flush(); started.countDown()
            release.await(20, TimeUnit.SECONDS)
            ex.close()   // the connection ends 990 bytes short
        }
        server.createContext("/") { ex -> val b = "<!doctype html><img src=/slow.png width=10 height=10><img src=/slow.png?b width=10 height=10>".toByteArray(); ex.responseHeaders.add("Content-Type", "text/html"); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) } }
        server.createContext("/slow.png?b") { }
        server.start(); base = "http://127.0.0.1:${server.address.port}"
    }
    @AfterTest fun stop() { release.countDown(); server.stop(0) }

    @Test fun closingThePageCancelsItsImagesQuietly() {
        val http = HttpClient()
        val p = Page(platform, http)
        p.javascriptEnabled = false
        p.loadHtml("<!doctype html><img src=/slow.png width=10 height=10><img src=/slow.png?b width=10 height=10>", "$base/")
        assertTrue(started.await(10, TimeUnit.SECONDS), "downloads did not start")
        p.shutdown()
        release.countDown()   // the downloads now end with an error, as an interrupted socket does on a phone
        val end = System.currentTimeMillis() + 10000
        while (System.currentTimeMillis() < end && logs.none { it.contains("cancelled") }) Thread.sleep(20)
        assertTrue(logs.none { it.startsWith("image ") }, logs.toString())
        assertTrue(logs.any { it.matches(Regex("images: [12] cancelled \\(page closed\\)")) }, logs.toString())
    }

    @Test fun aCutBodyIsAnErrorAndNotCached() {
        val http = HttpClient()
        release.countDown()
        assertFailsWith<java.io.IOException> { http.fetch(Request("$base/slow.png")) }
        assertNull(http.cache.get("$base/slow.png"))
    }
}

/** `flushCancelled` drains the counters while fetch threads still note cancellations: iterating with `toList()` (size, then `first()`) threw NoSuchElementException. */
class CancelledFlushRaceTest {
    private val platform = object : app.palladium.engine.page.Platform {
        override val measurer = object : app.palladium.engine.layout.TextMeasurer {
            override fun width(text: String, font: app.palladium.engine.layout.FontSpec) = text.length * 8.0
            override fun ascent(font: app.palladium.engine.layout.FontSpec) = 12.0
            override fun descent(font: app.palladium.engine.layout.FontSpec) = 4.0
        }
        override fun decodeImage(bytes: ByteArray, mime: String): app.palladium.engine.layout.ImageInfo? = null
        override fun log(msg: String) {}
    }
    @Test fun notingWhileFlushingNeverThrows() {
        val errors = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        repeat(300) {
            val p = app.palladium.engine.page.Page(platform, app.palladium.engine.net.HttpClient())
            p.shutdown()
            val go = java.util.concurrent.CountDownLatch(1)
            val ts = (0 until 3).map { n -> Thread { go.await(); try { repeat(200) { i -> p.noteCancelled("k${(i + n) % 3}"); p.flushCancelled() } } catch (e: Throwable) { errors.add(e) } }.also { it.start() } }
            go.countDown(); ts.forEach { it.join() }
        }
        assertTrue(errors.isEmpty(), "flushCancelled threw: ${errors.firstOrNull()}")
    }
}
