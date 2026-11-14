package app.palladium.engine.net

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream
import java.util.zip.InflaterInputStream

class Response(val url: String, val status: Int, val headers: Map<String, List<String>>, val body: ByteArray) {
    fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, true) }?.value?.firstOrNull()
    val contentType: String get() = header("content-type") ?: ""
    val mimeType: String get() = contentType.substringBefore(';').trim().lowercase()
    val ok get() = status in 200..299
    fun text(): String = Charsets.decode(body, contentType)
}

class Request(val url: String, val method: String = "GET", val headers: Map<String, String> = emptyMap(), val body: ByteArray? = null, val referrer: String? = null, val credentials: Boolean = true)

class Cookie(val name: String, var value: String, val domain: String, val hostOnly: Boolean, val path: String, var expires: Long?, val secure: Boolean, val httpOnly: Boolean, val sameSite: String)

class CookieJar {
    private val cookies = ArrayList<Cookie>()
    var persist: ((List<Cookie>) -> Unit)? = null

    @Synchronized fun all(): List<Cookie> = cookies.toList()
    @Synchronized fun load(list: List<Cookie>) { cookies.clear(); cookies.addAll(list) }
    @Synchronized fun clear() { cookies.clear(); persist?.invoke(cookies.toList()) }

    @Synchronized fun set(url: String, header: String, fromScript: Boolean = false) {
        val u = try { URI(url) } catch (e: Exception) { return }
        val host = u.host?.lowercase() ?: return
        val parts = header.split(';').map { it.trim() }
        val nv = parts.firstOrNull() ?: return
        val eq = nv.indexOf('='); if (eq <= 0) return
        val name = nv.substring(0, eq).trim(); val value = nv.substring(eq + 1).trim().trim('"')
        var domain = host; var hostOnly = true; var path = (u.path ?: "/").substringBeforeLast('/').ifEmpty { "/" }
        var expires: Long? = null; var secure = false; var httpOnly = false; var sameSite = "lax"
        for (a in parts.drop(1)) {
            val k = a.substringBefore('=').trim().lowercase(); val v = a.substringAfter('=', "").trim()
            when (k) {
                "domain" -> { val d = v.trimStart('.').lowercase(); if (host == d || host.endsWith(".$d")) { domain = d; hostOnly = false } else return }
                "path" -> if (v.startsWith("/")) path = v
                "max-age" -> v.toLongOrNull()?.let { expires = System.currentTimeMillis() + it * 1000 }
                "expires" -> if (expires == null) expires = parseDate(v)
                "secure" -> secure = true
                "httponly" -> httpOnly = true
                "samesite" -> sameSite = v.lowercase()
            }
        }
        if (fromScript && httpOnly) return
        cookies.removeAll { it.name == name && it.domain == domain && it.path == path }
        if (expires != null && expires!! < System.currentTimeMillis()) { persist?.invoke(cookies.toList()); return }
        cookies.add(Cookie(name, value, domain, hostOnly, path, expires, secure, httpOnly, sameSite))
        persist?.invoke(cookies.toList())
    }

    @Synchronized fun header(url: String, fromScript: Boolean = false): String? {
        val u = try { URI(url) } catch (e: Exception) { return null }
        val host = u.host?.lowercase() ?: return null
        val path = u.path?.ifEmpty { "/" } ?: "/"
        val secure = u.scheme == "https"
        val now = System.currentTimeMillis()
        cookies.removeAll { it.expires != null && it.expires!! < now }
        val match = cookies.filter { c ->
            (if (c.hostOnly) host == c.domain else host == c.domain || host.endsWith("." + c.domain)) &&
                (path == c.path || path.startsWith(c.path.trimEnd('/') + "/") || c.path == "/") && (!c.secure || secure) && (!fromScript || !c.httpOnly)
        }.sortedByDescending { it.path.length }
        if (match.isEmpty()) return null
        return match.joinToString("; ") { "${it.name}=${it.value}" }
    }

    private fun parseDate(s: String): Long? = try {
        java.time.ZonedDateTime.parse(s.replace('-', ' ').replace(WS_RUN, " ").let { it }, java.time.format.DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US)).toInstant().toEpochMilli()
    } catch (e: Exception) { try { java.time.ZonedDateTime.parse(s, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() } catch (e2: Exception) { null } }
}

object Charsets {
    fun decode(body: ByteArray, contentType: String): String {
        val cs = contentType.lowercase().substringAfter("charset=", "").trim().trim('"', '\'').substringBefore(';')
        if (body.size >= 3 && body[0] == 0xEF.toByte() && body[1] == 0xBB.toByte() && body[2] == 0xBF.toByte()) return String(body, 3, body.size - 3, kotlin.text.Charsets.UTF_8)
        if (body.size >= 2 && body[0] == 0xFE.toByte() && body[1] == 0xFF.toByte()) return String(body, kotlin.text.Charsets.UTF_16BE)
        if (body.size >= 2 && body[0] == 0xFF.toByte() && body[1] == 0xFE.toByte()) return String(body, kotlin.text.Charsets.UTF_16LE)
        var name = cs
        if (name.isEmpty() && (contentType.contains("html") || contentType.isEmpty())) {
            // sniff <meta charset>
            val head = String(body, 0, minOf(body.size, 4096), kotlin.text.Charsets.ISO_8859_1).lowercase()
            val m = META_CHARSET.find(head)
            if (m != null) name = m.groupValues[1]
        }
        if (name.isEmpty()) name = if (looksUtf8(body)) "utf-8" else "windows-1252"
        if (name == "iso-8859-1" || name == "latin1" || name == "us-ascii" || name == "ascii") name = "windows-1252"
        return try { String(body, java.nio.charset.Charset.forName(name)) } catch (e: Exception) { String(body, kotlin.text.Charsets.UTF_8) }
    }
    private fun looksUtf8(b: ByteArray): Boolean {
        var i = 0; val n = minOf(b.size, 65536)
        while (i < n) {
            val c = b[i].toInt() and 0xFF
            val extra = when { c < 0x80 -> 0; c shr 5 == 6 -> 1; c shr 4 == 14 -> 2; c shr 3 == 30 -> 3; else -> return false }
            for (k in 1..extra) { if (i + k >= b.size) return true; if ((b[i + k].toInt() and 0xC0) != 0x80) return false }
            i += extra + 1
        }
        return true
    }
}

/**
 * Blocking HTTP/1.1 client (the platform's HttpURLConnection) with redirects, cookies, decompression and an HTTP cache
 * ([HttpCache]: memory, plus disk when given a directory). Connections are kept alive between requests: every body is read to
 * its end and closed, never `disconnect()`ed, which on the JDK closes the socket and on Android cancels the pooled connection.
 * GETs of the same URL made while one is on its way share that response.
 */
class HttpClient(val cookies: CookieJar = CookieJar()) {
    var userAgent = "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Palladium/0.1 Mobile Safari/537.36"
    var acceptLanguage = "en-US,en;q=0.9"
    var timeoutMs = 20000
    var maxBytes = 40 * 1024 * 1024
    val cache = HttpCache()
    /** `localStorage` of the pages loaded through this client, by origin: in memory, for the session, separate for each client (so private tabs, which have their own, share none with normal ones). */
    val storage = WebStorage()
    /** Off for private tabs: nothing is kept, in memory or on disk, and no response is shared. */
    var cacheEnabled = true
    private val inflight = ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<Response>>()
    /** The connection each thread is using now, so that a closed page can cut its downloads short ([abort]). */
    private val active = ConcurrentHashMap<Thread, HttpURLConnection>()
    /**
     * Cuts short what [t] is downloading: a read that waits for a slow server doesn't answer Thread.interrupt, and until its timeout
     * the thread (and with it the closed page its task belongs to) would stay alive.
     */
    fun abort(t: Thread) { active[t]?.disconnect() }
    /** Requests that went to the network (diagnostics, tests). */
    val networkRequests = java.util.concurrent.atomic.AtomicInteger()

    /** Diagnostics only (desktop harnesses): sees every response and may replace it, to save a page's files or patch a script. */
    @Volatile var rewrite: ((Response) -> Response)? = null

    /** Diagnostics only (desktop harnesses): answers a request from a saved copy instead of the network (null: go to the network), so two builds see the same page. */
    @Volatile var replay: ((Request) -> Response?)? = null

    fun fetch(req: Request): Response = (replay?.invoke(req) ?: fetchRaw(req)).let { r -> rewrite?.invoke(r) ?: r }

    private fun fetchRaw(req: Request): Response {
        val scheme = req.url.substringBefore(':').lowercase()
        if (scheme == "data") return DataUrl.decode(req.url)
        if (scheme == "about") return Response(req.url, 200, mapOf("content-type" to listOf("text/html; charset=utf-8")), "<!doctype html><html><head><title></title></head><body></body></html>".toByteArray())
        if (scheme != "http" && scheme != "https") throw java.io.IOException("Unsupported scheme: $scheme")
        if (req.method != "GET" || req.body != null || !cacheEnabled || req.headers.keys.any { it.equals("cache-control", true) || it.equals("range", true) }) return network(req, null)
        val stale = cache.get(req.url)
        if (stale != null && stale.isFresh(System.currentTimeMillis())) return stale.response()
        val mine = java.util.concurrent.CompletableFuture<Response>()
        val other = inflight.putIfAbsent(req.url, mine)
        if (other != null) return try { other.get() } catch (e: java.util.concurrent.ExecutionException) {
            // the request we joined was cancelled (its page closed), not ours: ask again ourselves rather than fail with its interruption
            if ((e.cause is java.io.InterruptedIOException || e.cause is InterruptedException || e.cause is java.nio.channels.ClosedByInterruptException) && !Thread.currentThread().isInterrupted) return fetchRaw(req)
            throw (e.cause as? java.io.IOException) ?: java.io.IOException(e.cause)
        }
        try { return network(req, stale).also { mine.complete(it) } }
        catch (e: Throwable) { mine.completeExceptionally(e); throw e }
        finally { inflight.remove(req.url, mine) }
    }

    /** Ask the network; with [stale] (a cached copy past its freshness) as a conditional request that a 304 answers. */
    private fun network(req: Request, stale: HttpCache.Entry?): Response {
        var url = req.url; var method = req.method; var body = req.body
        var redirects = 0
        while (true) {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            active[Thread.currentThread()] = conn
            conn.connectTimeout = timeoutMs; conn.readTimeout = timeoutMs
            conn.requestMethod = method
            conn.setRequestProperty("User-Agent", userAgent)
            conn.setRequestProperty("Accept-Language", acceptLanguage)
            conn.setRequestProperty("Accept-Encoding", "gzip, deflate")
            if (!req.headers.keys.any { it.equals("accept", true) }) conn.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
            req.referrer?.let { conn.setRequestProperty("Referer", it) }
            for ((k, v) in req.headers) conn.setRequestProperty(k, v)
            if (stale != null && redirects == 0) { stale.etag?.let { conn.setRequestProperty("If-None-Match", it) }; stale.lastModified?.let { conn.setRequestProperty("If-Modified-Since", it) } }
            if (req.credentials) cookies.header(url)?.let { conn.setRequestProperty("Cookie", it) }
            networkRequests.incrementAndGet()
            try {
                if (body != null && method != "GET" && method != "HEAD") { conn.doOutput = true; conn.outputStream.use { it.write(body) } }
                val status = conn.responseCode
                val headers = conn.headerFields.filterKeys { it != null }
                if (req.credentials) headers.entries.filter { it.key.equals("set-cookie", true) }.forEach { e -> e.value.forEach { cookies.set(url, it) } }
                if (status in REDIRECTS && redirects < 20) {
                    val loc = conn.getHeaderField("Location")
                    if (loc != null) {
                        drain(conn)   // the connection goes back to the pool for the next hop
                        url = URI(url).resolve(loc.replace(" ", "%20")).toString()
                        if (status == 303 || (status in setOf(301, 302) && method == "POST")) { method = "GET"; body = null }
                        redirects++
                        continue
                    }
                }
                if (status == 304 && stale != null && redirects == 0) {
                    drain(conn)
                    return cache.revalidated(req.url, stale, headers, System.currentTimeMillis()).response()
                }
                val stream: InputStream? = try { conn.inputStream } catch (e: java.io.IOException) { conn.errorStream }
                val bytes = stream?.let { s -> readAll(conn, if (status == 204 || method == "HEAD") s else when (conn.contentEncoding?.lowercase()) { "gzip", "x-gzip" -> GZIPInputStream(s); "deflate" -> InflaterInputStream(s); else -> s }) } ?: ByteArray(0)
                // a body that ended before its Content-Length is a cut connection, never a response to cache or decode
                if (method == "GET" && status == 200 && conn.contentEncoding == null && conn.contentLengthLong >= 0 && bytes.size < conn.contentLengthLong) throw java.io.IOException("Truncated body: ${bytes.size} of ${conn.contentLengthLong} bytes")
                val resp = Response(url, status, headers, bytes)
                if (method == "GET" && status == 200 && cacheEnabled) cache.put(req.url, resp, System.currentTimeMillis())
                return resp
            } catch (e: Throwable) {
                conn.disconnect()   // a broken exchange must not go back to the pool
                // cut short by [abort] after the thread was interrupted: say "cancelled", as a page that shared this request expects (see fetchRaw)
                if (e is java.io.IOException && e !is java.io.InterruptedIOException && Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException("cancelled").also { it.initCause(e) }
                throw e
            }
            finally { active.remove(Thread.currentThread(), conn) }
        }
    }

    fun clearCache() = cache.clear()

    /** Read a redirect's or 304's (short) body to its end, so the connection can be reused. */
    private fun drain(conn: HttpURLConnection) {
        val s = try { conn.inputStream } catch (e: java.io.IOException) { conn.errorStream } ?: return
        val buf = ByteArray(8192); var total = 0
        s.use { while (true) { val n = it.read(buf); if (n < 0) break; total += n; if (total > 65536) { conn.disconnect(); break } } }
    }

    private fun readAll(conn: HttpURLConnection, s: InputStream): ByteArray {
        val len = conn.contentLengthLong
        val out = ByteArrayOutputStream(if (len in 1..maxBytes.toLong()) len.toInt() else 16384)
        val buf = ByteArray(16384)
        s.use { while (true) { val n = it.read(buf); if (n < 0) break; out.write(buf, 0, n); if (out.size() > maxBytes) { conn.disconnect(); break } } }
        return out.toByteArray()
    }

    private companion object {
        val REDIRECTS = setOf(301, 302, 303, 307, 308)
        init {
            // idle connections the platform keeps for reuse: 5 by default (per host on the JDK, in all on Android), fewer than a page
            // fetches in parallel, so connections were closed and handshaken again. Read when the platform's HTTP classes load.
            if (System.getProperty("http.maxConnections") == null) System.setProperty("http.maxConnections", "16")
            // the JDK's HttpURLConnection silently drops `Origin` (a "restricted header"): cross-origin fetches then get no CORS headers back from servers that vary on it
            // (the desktop harnesses and tests only: Android's HttpURLConnection sends it)
            if (System.getProperty("sun.net.http.allowRestrictedHeaders") == null) System.setProperty("sun.net.http.allowRestrictedHeaders", "true")
        }
    }
}

object DataUrl {
    fun decode(url: String): Response {
        val comma = url.indexOf(',')
        val meta = url.substring(5, if (comma < 0) url.length else comma)
        val data = if (comma < 0) "" else url.substring(comma + 1)
        val b64 = meta.endsWith(";base64")
        val mime = meta.removeSuffix(";base64").ifEmpty { "text/plain;charset=US-ASCII" }
        val bytes = if (b64) java.util.Base64.getMimeDecoder().decode(percentDecode(data).toString(kotlin.text.Charsets.ISO_8859_1).replace(WS_ONE, "")) else percentDecode(data)
        return Response(url, 200, mapOf("content-type" to listOf(mime)), bytes)
    }
    fun percentDecode(s: String): ByteArray {
        val out = ByteArrayOutputStream(); var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '%' && i + 2 < s.length + 0 && i + 2 <= s.length - 1 + 0 + 1 - 0 && i + 2 < s.length + 1) {
                val h = s.substring(i + 1, minOf(i + 3, s.length)).toIntOrNull(16)
                if (h != null && i + 2 < s.length) { out.write(h); i += 3; continue }
            }
            for (b in c.toString().toByteArray(kotlin.text.Charsets.UTF_8)) out.write(b.toInt())
            i++
        }
        return out.toByteArray()
    }
}

private val WS_RUN = Regex("\\s+")
private val WS_ONE = Regex("\\s")
private val META_CHARSET = Regex("<meta[^>]+charset\\s*=\\s*[\"']?([a-z0-9_\\-]+)")
