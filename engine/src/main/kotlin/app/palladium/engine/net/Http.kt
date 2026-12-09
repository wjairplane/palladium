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

/**
 * A request as a browser makes it. [referrer] is the URL of the document that made it (null: the user did, from the address bar), reduced to a
 * `Referer` by the policy ([referrerPolicy], "" = the default) when it is sent. [mode]/[destination] are the Fetch ones (`navigate`/`document`,
 * `no-cors`/`script`, `cors`/`empty`...) and give `Sec-Fetch-Mode`/`-Dest`; [userActivated] a navigation the user started (`Sec-Fetch-User`).
 */
class Request(
    val url: String, val method: String = "GET", val headers: Map<String, String> = emptyMap(), val body: ByteArray? = null,
    val referrer: String? = null, val credentials: Boolean = true,
    val mode: String = "cors", val destination: String = "empty", val userActivated: Boolean = false, val referrerPolicy: String = "",
    /** Who made the request, for `Sec-Fetch-Site`, `Origin` and SameSite cookies: the document's URL, or null for the user. Normally the referrer; differs when `noreferrer` hides it. */
    val initiator: String? = referrer,
)

class Cookie(val name: String, var value: String, val domain: String, val hostOnly: Boolean, val path: String, var expires: Long?, val secure: Boolean, val httpOnly: Boolean, val sameSite: String)

/**
 * Cookies by RFC 6265bis: `Domain`/`Path` matching, `Max-Age` before `Expires` (capped at 400 days, as Chromium does), `Secure` only from a secure origin,
 * `SameSite=None` only with `Secure` and `Lax` by default, the `__Secure-` and `__Host-` prefixes, no overwriting of HttpOnly cookies from script, and the
 * order of the `Cookie` header (longer paths first, then oldest first). Not modelled: `Partitioned` (CHIPS) cookies are kept like any other, the
 * two-minute cross-site POST exception for default-Lax cookies, third-party cookie blocking, the public suffix list (a `Domain` with no dot is refused).
 */
class CookieJar {
    /** How the request relates to the cookie's site: the user or the same site, a cross-site top-level GET navigation (Lax cookies go along) or any other cross-site request. */
    enum class Site { SAME, CROSS_NAVIGATION, CROSS }

    private val cookies = ArrayList<Cookie>()
    var persist: ((List<Cookie>) -> Unit)? = null

    @Synchronized fun all(): List<Cookie> = cookies.toList()
    @Synchronized fun load(list: List<Cookie>) { cookies.clear(); cookies.addAll(list) }
    @Synchronized fun clear() { cookies.clear(); persist?.invoke(cookies.toList()) }

    private fun secureContext(u: URI, host: String) = u.scheme == "https" || host == "localhost" || host.endsWith(".localhost") || host == "127.0.0.1" || host == "[::1]"

    @Synchronized fun set(url: String, header: String, fromScript: Boolean = false) {
        val u = try { URI(url) } catch (e: Exception) { return }
        if (u.scheme != "http" && u.scheme != "https") return
        val host = u.host?.lowercase() ?: return
        val parts = header.split(';').map { it.trim() }
        val nv = parts.firstOrNull() ?: return
        val eq = nv.indexOf('='); if (eq <= 0) return
        val name = nv.substring(0, eq).trim(); val value = nv.substring(eq + 1).trim()
        if (name.isEmpty() || name.length + value.length > 4096 || (name + value).any { it == '\u0000' || it == '\r' || it == '\n' }) return
        var domain = host; var hostOnly = true; var path = (u.path ?: "/").let { p -> if (!p.startsWith("/") || p.count { it == '/' } <= 1) "/" else p.substringBeforeLast('/') }
        var pathAttr = false
        var maxAge: Long? = null; var expiresAttr: Long? = null
        var secure = false; var httpOnly = false; var sameSite = "lax"
        for (a in parts.drop(1)) {
            val k = a.substringBefore('=').trim().lowercase(); val v = a.substringAfter('=', "").trim()
            when (k) {
                "domain" -> if (v.isNotEmpty()) {
                    val d = v.trimStart('.').lowercase()
                    val ip = host.all { it.isDigit() || it == '.' } || host.startsWith("[")
                    if (d == host) { domain = d; hostOnly = false }
                    else if (!ip && d.contains('.') && host.endsWith(".$d")) { domain = d; hostOnly = false } else return
                }
                "path" -> if (v.startsWith("/")) { path = v; pathAttr = true }
                "max-age" -> if (v.isNotEmpty() && (v[0].isDigit() || v[0] == '-') && v.drop(1).all { it.isDigit() }) maxAge = v.toLongOrNull() ?: (if (v[0] == '-') Long.MIN_VALUE else Long.MAX_VALUE)
                "expires" -> expiresAttr = parseDate(v)
                "secure" -> secure = true
                "httponly" -> httpOnly = true
                "samesite" -> sameSite = when (v.lowercase()) { "strict" -> "strict"; "none" -> "none"; else -> "lax" }
            }
        }
        val now = System.currentTimeMillis()
        val cap = now + 400L * 24 * 3600 * 1000
        var expires: Long? = when {
            maxAge != null -> if (maxAge!! <= 0) 0L else if (maxAge!! > (cap - now) / 1000) cap else now + maxAge!! * 1000
            expiresAttr != null -> minOf(expiresAttr!!, cap)
            else -> null
        }
        val secureOrigin = secureContext(u, host)
        if (secure && !secureOrigin) return                       // a Secure cookie can't be set over plain http
        if (sameSite == "none" && !secure) return                  // SameSite=None needs Secure
        if (name.startsWith("__Secure-", true) && !secure) return
        if (name.startsWith("__Host-", true) && !(secure && hostOnly && pathAttr && path == "/")) return
        val i = cookies.indexOfFirst { it.name == name && it.domain == domain && it.path == path && it.hostOnly == hostOnly }
        if (i >= 0) {
            val old = cookies[i]
            if (fromScript && old.httpOnly) return                 // script can't replace an HttpOnly cookie
            if (old.secure && !secureOrigin) return                // nor can a plain-http page replace a Secure one
        }
        if (fromScript && httpOnly) return
        if (expires != null && expires!! <= now) { if (i >= 0) cookies.removeAt(i); persist?.invoke(cookies.toList()); return }
        val c = Cookie(name, value, domain, hostOnly, path, expires, secure, httpOnly, sameSite)
        if (i >= 0) cookies[i] = c else cookies.add(c)             // a replaced cookie keeps its creation order
        persist?.invoke(cookies.toList())
    }

    /** The `Cookie` header for [url] ([site]: how the request relates to the cookies' site; [fromScript]: `document.cookie`, which has no HttpOnly ones), or null. */
    @Synchronized fun header(url: String, fromScript: Boolean = false, site: Site = Site.SAME): String? {
        val m = matching(url, fromScript, site)
        return if (m.isEmpty()) null else m.joinToString("; ") { "${it.name}=${it.value}" }
    }

    /** The names of the cookies [header] would send (diagnostics: values are never logged). */
    @Synchronized fun names(url: String, site: Site = Site.SAME): List<String> = matching(url, false, site).map { it.name }

    private fun matching(url: String, fromScript: Boolean, site: Site): List<Cookie> {
        val u = try { URI(url) } catch (e: Exception) { return emptyList() }
        val host = u.host?.lowercase() ?: return emptyList()
        val path = u.path?.ifEmpty { "/" } ?: "/"
        val secure = secureContext(u, host)
        val now = System.currentTimeMillis()
        cookies.removeAll { it.expires != null && it.expires!! <= now }
        return cookies.filter { c ->
            (if (c.hostOnly) host == c.domain else host == c.domain || host.endsWith("." + c.domain)) &&
                (path == c.path || path.startsWith(c.path.trimEnd('/') + "/") || c.path == "/") && (!c.secure || secure) && (!fromScript || !c.httpOnly) &&
                when (c.sameSite) { "none" -> true; "strict" -> site == Site.SAME; else -> site != Site.CROSS }
        }.sortedByDescending { it.path.length }
    }

    /** RFC 6265 5.1.1: any mix of delimiters, a time (h:m:s), a day, a month name and a year (two digits: 70-99 is 19xx, 0-69 is 20xx). */
    private fun parseDate(s: String): Long? {
        var h = -1; var mi = 0; var sec = 0; var day = -1; var mon = -1; var year = -1
        for (t in s.split(Regex("[\\x09\\x20-\\x2F\\x3B-\\x40\\x5B-\\x60\\x7B-\\x7E]+")).filter { it.isNotEmpty() }) {
            val tm = TIME.matchEntire(t)
            if (h < 0 && tm != null) { h = tm.groupValues[1].toInt(); mi = tm.groupValues[2].toInt(); sec = tm.groupValues[3].toInt(); continue }
            if (day < 0 && DIGITS12.matches(t)) { day = t.takeWhile { it.isDigit() }.toInt(); continue }
            if (mon < 0 && t.length >= 3) { val m = MONTHS.indexOf(t.substring(0, 3).lowercase()); if (m >= 0) { mon = m; continue } }
            if (year < 0 && Regex("\\d{2,4}").matches(t)) { year = t.toInt(); continue }
        }
        if (year in 70..99) year += 1900 else if (year in 0..69) year += 2000
        if (h < 0 || day !in 1..31 || mon < 0 || year < 1601 || h > 23 || mi > 59 || sec > 59) return null
        return try { java.time.LocalDateTime.of(year, mon + 1, day, h, mi, sec).toInstant(java.time.ZoneOffset.UTC).toEpochMilli() } catch (e: Exception) { null }
    }
    private companion object {
        val TIME = Regex("(\\d{1,2}):(\\d{1,2}):(\\d{1,2})(?:\\D.*)?")
        val DIGITS12 = Regex("\\d{1,2}(?:\\D.*)?")
        val MONTHS = listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")
    }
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
    var userAgent = MOBILE_UA
    /** Sent as `Accept-Language`; the app sets it from the device's languages ([acceptLanguageFor]), and `navigator.languages` follows it. */
    @Volatile var acceptLanguage = "en-US,en;q=0.9"
    /** The Android version the app reports as `Sec-CH-UA-Platform-Version` (set from the device; Chrome's User-Agent itself is frozen at Android 10). */
    @Volatile var platformVersion = "10.0.0"
    /** `Sec-CH-Prefers-Color-Scheme`, for sites that ask for it: the app sets it with its dark-pages setting. */
    @Volatile var prefersDark = false
    /** The client hints each origin asked for with `Accept-CH` (lower-case names); they go with later requests to that origin, as a browser does. */
    private val hintsAsked = ConcurrentHashMap<String, Set<String>>()
    /** Diagnostics: gets one line per request that goes to the network (method, URL, every header in the order sent with cookie *names* only, then the status and any redirect). */
    @Volatile var trace: ((url: String, line: String) -> Unit)? = null
    var timeoutMs = 20000
    var maxBytes = 40 * 1024 * 1024
    val cache = HttpCache()
    /** `localStorage` of the pages loaded through this client, by origin: in memory, for the session, separate for each client (so private tabs, which have their own, share none with normal ones). */
    val storage = WebStorage()
    /** The objects behind `blob:` URLs made by page scripts (see [BlobStore]). */
    val blobs = BlobStore()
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
        if (scheme == "blob") return blobs.response(req.url) ?: throw java.io.IOException("Failed to fetch a blob URL that does not exist or was revoked")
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
            val site = cookieSite(req, url, method)
            val hdrs = requestHeaders(req, url, method, redirects > 0 && method != req.method, stale?.takeIf { redirects == 0 },
                if (req.credentials) cookies.header(url, site = site) else null)
            for ((k, v) in hdrs) conn.setRequestProperty(k, v)
            trace?.let { t -> t(url, describe(method, url, hdrs, if (req.credentials) cookies.names(url, site) else emptyList())) }
            networkRequests.incrementAndGet()
            try {
                // a POST/PUT/PATCH without a body still says `Content-Length: 0`, as browsers do: without it servers answer 411 (Google's `gen_204` beacons did, which its own error reporter then reports)
                if (method != "GET" && method != "HEAD" && (body != null || method == "POST" || method == "PUT" || method == "PATCH")) { conn.doOutput = true; conn.outputStream.use { it.write(body ?: ByteArray(0)) } }
                val status = conn.responseCode
                val headers = conn.headerFields.filterKeys { it != null }
                headers.entries.filter { it.key.equals("accept-ch", true) || it.key.equals("critical-ch", true) }.flatMap { it.value }.flatMap { it.split(',') }.map { it.trim().lowercase() }.filter { it.startsWith("sec-ch-") }.toSet()
                    .takeIf { it.isNotEmpty() }?.let { hintsAsked[RequestPolicy.origin(url)] = it }
                trace?.let { t -> t(url, "  -> $status" + (conn.getHeaderField("Location")?.let { " Location: $it" } ?: "") + " set-cookie: " + headers.entries.filter { it.key.equals("set-cookie", true) }.flatMap { it.value }.joinToString(", ") { it.substringBefore('=') }) }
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
                val bytes = stream?.let { s -> readAll(conn, if (status == 204 || method == "HEAD") s else when (conn.contentEncoding?.lowercase()) { "gzip", "x-gzip" -> GZIPInputStream(s); "deflate" -> InflaterInputStream(s); "br" -> java.io.ByteArrayInputStream(app.palladium.engine.font.Brotli.decode(s.use { it.readBytes() }, maxOutput = maxBytes)); else -> s }) } ?: ByteArray(0)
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

    /** What the site context of a request is for SameSite cookies (see [CookieJar.Site]). */
    private fun cookieSite(req: Request, url: String, method: String): CookieJar.Site = when {
        req.initiator == null || RequestPolicy.sameSite(req.initiator, url) -> CookieJar.Site.SAME
        req.mode == "navigate" && method == "GET" -> CookieJar.Site.CROSS_NAVIGATION
        else -> CookieJar.Site.CROSS
    }

    /**
     * Every header of a request to [url], in the order a Chromium-based browser sends them: client hints, Upgrade-Insecure-Requests, User-Agent, the
     * caller's own (Content-Type, Origin, custom), Accept, Sec-Fetch-*, Referer, Accept-Encoding, Accept-Language, Cookie and the cache validators.
     * [dropBody] is a redirect that turned a POST into a GET: its body headers are gone. Client hints are sent only when the User-Agent claims
     * Chromium (nothing is made up for another one), and with `Sec-Fetch-*` only to a secure origin (https or localhost), as browsers do.
     */
    internal fun requestHeaders(req: Request, url: String, method: String, dropBody: Boolean, stale: HttpCache.Entry?, cookie: String?): LinkedHashMap<String, String> {
        val h = LinkedHashMap<String, String>()
        val names = HashMap<String, String>()   // lower case -> the key used in [h]
        fun put(k: String, v: String) { names[k.lowercase()]?.let { h.remove(it) }; names[k.lowercase()] = k; h[k] = v }
        fun has(k: String) = names.containsKey(k.lowercase())
        val navigate = req.mode == "navigate"
        val secure = url.startsWith("https:", true) || url.substringAfter("://", "").substringBefore('/').substringBefore(':').let { it == "localhost" || it == "127.0.0.1" }
        val ua = userAgent
        val chrome = RequestPolicy.chromeMajor(ua)
        if (chrome != null && secure) {
            val hints = java.util.TreeMap<String, String>()
            hints["sec-ch-ua"] = RequestPolicy.secChUa(chrome); hints["sec-ch-ua-mobile"] = if (RequestPolicy.isMobile(ua)) "?1" else "?0"; hints["sec-ch-ua-platform"] = "\"${RequestPolicy.platformName(ua)}\""
            // the high-entropy ones only for an origin that asked (Accept-CH), like a browser: Google asks for these on every response
            hintsAsked[RequestPolicy.origin(url)]?.let { asked ->
                for (n in asked) when (n) {
                    "sec-ch-prefers-color-scheme" -> hints[n] = if (prefersDark) "dark" else "light"
                    "sec-ch-ua-arch", "sec-ch-ua-model" -> hints[n] = "\"\""
                    "sec-ch-ua-bitness" -> hints[n] = "\"64\""
                    "sec-ch-ua-form-factors" -> hints[n] = if (RequestPolicy.isMobile(ua)) "\"Mobile\"" else "\"Desktop\""
                    "sec-ch-ua-full-version" -> hints[n] = "\"$chrome.0.0.0\""
                    "sec-ch-ua-full-version-list" -> hints[n] = RequestPolicy.secChUa(chrome, full = true)
                    "sec-ch-ua-platform-version" -> hints[n] = "\"$platformVersion\""
                    "sec-ch-ua-wow64" -> hints[n] = "?0"
                }
            }
            for ((k, v) in hints) put(k, v)
        }
        if (navigate) put("Upgrade-Insecure-Requests", "1")
        put("User-Agent", ua)
        for ((k, v) in req.headers) if (!(dropBody && (k.equals("content-type", true) || k.equals("content-length", true)))) put(k, v)
        if (method != "GET" && method != "HEAD" && !has("origin") && !dropBody && req.initiator != null) put("Origin", RequestPolicy.origin(req.initiator))
        if (!has("accept")) put("Accept", if (req.destination == "document") NAVIGATION_ACCEPT else "*/*")
        if (secure) {
            put("Sec-Fetch-Site", RequestPolicy.fetchSite(req.initiator, url)); put("Sec-Fetch-Mode", req.mode)
            if (navigate && req.userActivated) put("Sec-Fetch-User", "?1")
            put("Sec-Fetch-Dest", req.destination)
        }
        RequestPolicy.referer(req.referrer, url, req.referrerPolicy)?.let { put("Referer", it) }
        // a caller that names its own (media Range requests send `identity;q=1, *;q=0`, as Chromium does: a compressed byte range is meaningless) keeps it
        if (!has("accept-encoding")) put("Accept-Encoding", "gzip, deflate, br")
        put("Accept-Language", acceptLanguage)
        if (cookie != null) put("Cookie", cookie)
        if (stale != null) { stale.etag?.let { put("If-None-Match", it) }; stale.lastModified?.let { put("If-Modified-Since", it) } }
        return h
    }

    private fun describe(method: String, url: String, h: Map<String, String>, cookieNames: List<String>): String =
        "$method $url | " + h.entries.joinToString(" | ") { (k, v) -> "$k: " + (if (k.equals("cookie", true)) cookieNames.joinToString(", ", "[", "]") else v) }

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

    companion object {
        /**
         * What Palladium sends. The shape is Chrome's own reduced User-Agent (Chrome freezes everything but the major version, so any recent one looks alike:
         * `Android 10; K`, `Chrome/<major>.0.0.0`) with Palladium's token last, the way Edge (`EdgA/`) and Opera (`OPR/`) add theirs: sites that decide by
         * the browser family and version recognise a current Chromium engine, and the Palladium token keeps it honest about what is really browsing.
         * The previous UA had no `Chrome/` or `Version/` token at all, which no real browser sends. Client hints (`Sec-CH-UA`) follow from it.
         */
        const val MOBILE_UA = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Mobile Safari/537.36 Palladium/0.1"
        const val DESKTOP_UA = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36 Palladium/0.1"

        /** Chromium's Accept for a navigation. */
        const val NAVIGATION_ACCEPT = "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8,application/signed-exchange;v=b3;q=0.7"

        /** `Accept-Language` for the device's languages (BCP 47 tags, most preferred first): `ko-KR,ko;q=0.9,en-US;q=0.8,en;q=0.7`, as Chromium forms it; English is always last so servers have a fallback. */
        fun acceptLanguageFor(tags: List<String>): String {
            val all = ArrayList<String>()
            // Chromium sends the language only: Android's tags carry Unicode extensions (`en-US-u-fw-sun-mu-celsius`: first weekday, temperature unit), which would
            // reach navigator.language and Google's `hl=` as nonsense (`hl=en-KR` was seen); everything from the first singleton subtag (`-u-`, `-x-`) on is cut
            fun plain(t: String): String { val p = t.replace('_', '-').split('-'); val cut = p.drop(1).indexOfFirst { it.length == 1 }; return if (cut < 0) p.joinToString("-") else p.take(cut + 1).joinToString("-") }
            for (t in tags.map { plain(it) }.filter { it.isNotBlank() && it != "und" }) { all.add(t); if ('-' in t && t.substringBefore('-') !in all) all.add(t.substringBefore('-')) }
            if (all.none { it.startsWith("en") }) { all.add("en-US"); all.add("en") }
            return all.distinct().take(8).mapIndexed { i, t -> if (i == 0) t else "$t;q=${"%.1f".format(java.util.Locale.US, maxOf(0.1, 1.0 - 0.1 * i))}" }.joinToString(",")
        }
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)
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

private val WS_ONE = Regex("\\s")
private val META_CHARSET = Regex("<meta[^>]+charset\\s*=\\s*[\"']?([a-z0-9_\\-]+)")
