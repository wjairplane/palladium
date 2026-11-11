package app.palladium.engine

import app.palladium.engine.net.HttpClient
import app.palladium.engine.net.Request
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class HttpCacheTest {
    private val servers = ArrayList<HttpServer>()
    private val ports: MutableSet<Int> = ConcurrentHashMap.newKeySet()
    private val hits = ConcurrentHashMap<String, AtomicInteger>()
    @AfterTest fun stop() = servers.forEach { it.stop(0) }

    private fun server(handler: (HttpExchange) -> Unit): String {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.executor = Executors.newCachedThreadPool()
        s.createContext("/") { ex -> ports.add(ex.remoteAddress.port); hits.getOrPut(ex.requestURI.path) { AtomicInteger() }.incrementAndGet(); try { handler(ex) } finally { ex.close() } }
        s.start(); servers.add(s)
        return "http://127.0.0.1:${s.address.port}"
    }
    private fun HttpExchange.reply(body: ByteArray, status: Int = 200, type: String = "text/css", vararg headers: Pair<String, String>) {
        responseHeaders.add("Content-Type", type)
        for ((k, v) in headers) responseHeaders.add(k, v)
        sendResponseHeaders(status, if (body.isEmpty()) -1 else body.size.toLong()); if (body.isNotEmpty()) responseBody.write(body)
    }
    private fun hits(path: String) = hits[path]?.get() ?: 0
    private val css = ByteArray(5000) { 'a'.code.toByte() }

    @Test fun connectionsAreReused() {
        val base = server { ex ->
            when (ex.requestURI.path) {
                "/r" -> ex.reply("moved".toByteArray(), 302, headers = arrayOf("Location" to "/a"))
                "/gz" -> { val b = java.io.ByteArrayOutputStream().also { o -> java.util.zip.GZIPOutputStream(o).use { it.write(css) } }.toByteArray(); ex.reply(b, headers = arrayOf("Content-Encoding" to "gzip")) }
                "/404" -> ex.reply("nope".toByteArray(), 404)
                else -> ex.reply(css)
            }
        }
        val c = HttpClient().also { it.cacheEnabled = false }
        repeat(4) { assertEquals(5000, c.fetch(Request("$base/a")).body.size) }
        assertEquals(5000, c.fetch(Request("$base/r")).body.size)
        assertContentEquals(css, c.fetch(Request("$base/gz")).body)
        assertEquals(404, c.fetch(Request("$base/404")).status)
        assertEquals(5000, c.fetch(Request("$base/a")).body.size)
        assertEquals(1, ports.size, "one connection for all requests")
    }

    @Test fun freshCopiesAreUsedAndNoStoreIsNot() {
        val base = server { ex ->
            when (ex.requestURI.path) {
                "/fresh" -> ex.reply(css, headers = arrayOf("Cache-Control" to "max-age=60", "Set-Cookie" to "s=1"))
                "/nostore" -> ex.reply(css, headers = arrayOf("Cache-Control" to "no-store, max-age=60"))
                "/html" -> ex.reply("<p>".toByteArray(), type = "text/html", headers = arrayOf("Cache-Control" to "max-age=60"))
                "/vary" -> ex.reply(css, headers = arrayOf("Cache-Control" to "max-age=60", "Vary" to "Cookie"))
                else -> ex.reply(css)
            }
        }
        val c = HttpClient()
        repeat(3) { c.fetch(Request("$base/fresh")); c.fetch(Request("$base/nostore")); c.fetch(Request("$base/html")); c.fetch(Request("$base/vary")) }
        assertEquals(1, hits("/fresh")); assertEquals(3, hits("/nostore")); assertEquals(3, hits("/html")); assertEquals(3, hits("/vary"))
        assertNull(c.fetch(Request("$base/fresh")).header("set-cookie"), "a cached copy carries no cookies")
        c.clearCache(); c.fetch(Request("$base/fresh")); assertEquals(2, hits("/fresh"))
    }

    @Test fun staleCopiesAreRevalidated() {
        val base = server { ex ->
            if (ex.requestHeaders.getFirst("If-None-Match") == "\"v1\"") ex.reply(ByteArray(0), 304, headers = arrayOf("ETag" to "\"v1\""))
            else ex.reply(css, headers = arrayOf("Cache-Control" to "no-cache", "ETag" to "\"v1\""))
        }
        val c = HttpClient()
        val a = c.fetch(Request("$base/e")); val b = c.fetch(Request("$base/e"))
        assertEquals(2, hits("/e"))
        assertEquals(200, b.status); assertContentEquals(a.body, b.body)
        assertEquals(1, ports.size)
    }

    @Test fun diskCacheSurvivesANewClientAndPrivateClientsWriteNothing() {
        val dir = kotlin.io.path.createTempDirectory("pcache").toFile()
        try {
            val base = server { ex -> ex.reply(css, type = "image/png", headers = arrayOf("Cache-Control" to "max-age=600")) }
            val c1 = HttpClient().also { it.cache.dir = dir }
            c1.fetch(Request("$base/img.png")); c1.cache.flush()
            assertEquals(1, dir.listFiles()!!.size)
            val c2 = HttpClient().also { it.cache.dir = dir }
            assertContentEquals(css, c2.fetch(Request("$base/img.png")).body)
            assertEquals(1, hits("/img.png"), "served from disk")
            val priv = HttpClient().also { it.cache.dir = dir; it.cacheEnabled = false }
            priv.fetch(Request("$base/other.png")); priv.cache.flush()
            assertEquals(1, dir.listFiles()!!.size, "a private client stores nothing")
            assertEquals(1, hits("/other.png"))
            // the disk copy is bounded
            val c3 = HttpClient().also { it.cache.dir = dir; it.cache.diskBytes = 16_000; it.cache.memBytes = 0 }
            repeat(8) { c3.fetch(Request("$base/n$it.png")) }; c3.cache.flush()
            assertTrue(dir.listFiles()!!.sumOf { it.length() } <= 16_000)
        } finally { dir.deleteRecursively() }
    }

    @Test fun concurrentRequestsForOneUrlShareOneResponse() {
        val base = server { ex -> Thread.sleep(300); ex.reply(css, headers = arrayOf("Cache-Control" to "no-cache")) }
        val c = HttpClient()
        val pool = Executors.newFixedThreadPool(4)
        val fs = (1..4).map { pool.submit<Int> { c.fetch(Request("$base/slow")).body.size } }
        fs.forEach { assertEquals(5000, it.get()) }
        pool.shutdown()
        assertEquals(1, hits("/slow"))
    }
}
