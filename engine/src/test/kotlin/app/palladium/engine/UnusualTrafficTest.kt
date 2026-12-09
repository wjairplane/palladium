package app.palladium.engine

import app.palladium.engine.browser.Tab
import app.palladium.engine.browser.TabListener
import app.palladium.engine.dom.Element
import app.palladium.engine.layout.*
import app.palladium.engine.net.CookieJar
import app.palladium.engine.net.HttpClient
import app.palladium.engine.net.Request
import app.palladium.engine.net.RequestPolicy
import app.palladium.engine.page.*
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.*

/**
 * What a site's bot detection sees of a request or a script (found chasing Google's "unusual traffic" page): the cookie jar's rules, the headers of
 * navigations and subresources against a mainstream browser's, `isTrusted`, and the numbers `navigator` and `window` report.
 */
class UnusualTrafficTest {
    // ------------------------------------------------------------------ cookie jar
    private fun jar(vararg sets: Pair<String, String>) = CookieJar().also { j -> for ((u, h) in sets) j.set(u, h) }
    private val g = "https://www.google.com/search?q=cat"

    @Test fun googleStyleCookiesAreKeptAndSentBackWithValuesIntact() {
        val j = jar(
            g to "AEC=abc123; expires=Thu, 28-May-2037 12:00:00 GMT; path=/; domain=.google.com; Secure; HttpOnly; SameSite=lax",
            g to "NID=511=xyz; expires=Mon, 01-Jun-2037 10:00:00 GMT; path=/; domain=.google.com; HttpOnly",
            g to "__Secure-ENID=27.SE=q; Max-Age=34560000; Domain=.google.com; Path=/; Secure; HttpOnly; SameSite=lax; Partitioned",
            g to "SOCS=\"CAESHA\"; Max-Age=31536000; Path=/; Domain=google.com; Secure; SameSite=lax",
        )
        val sent = j.header("https://www.google.com/search?q=cat&ei=1")!!
        assertEquals(setOf("AEC=abc123", "NID=511=xyz", "__Secure-ENID=27.SE=q", "SOCS=\"CAESHA\""), sent.split("; ").toSet(), "quotes in a value are part of it")
        assertNotNull(j.header("https://accounts.google.com/"), "a domain cookie goes to subdomains")
        assertEquals("NID=511=xyz", j.header("http://www.google.com/"), "Secure cookies are not sent over http")
        assertNull(j.header("https://www.google.com.evil.test/"))
        assertEquals("SOCS=\"CAESHA\"", j.header("https://www.google.com/", fromScript = true), "document.cookie hides the HttpOnly ones")
    }

    @Test fun hyphenatedAndOtherExpiresFormatsAreParsedAndPastDatesDelete() {
        val j = jar(g to "a=1; Expires=Thu, 28-May-2037 12:00:00 GMT", g to "b=2; Expires=Thu, 1 Jan 1970 00:00:00 GMT", g to "c=3; expires=Sun Nov  6 08:49:37 2037", g to "d=4; Expires=garbage")
        assertEquals("a=1; c=3; d=4".split("; ").toSet(), j.header(g)!!.split("; ").toSet())
        val a = j.all().first { it.name == "a" }
        assertTrue(a.expires!! <= System.currentTimeMillis() + 401L * 24 * 3600 * 1000, "capped at 400 days")
        assertNull(j.all().first { it.name == "d" }.expires, "an unreadable date makes a session cookie")
    }

    @Test fun maxAgeWinsOverExpiresAndHugeOrZeroValuesBehave() {
        val j = jar(g to "a=1; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Max-Age=1000", g to "b=2; Max-Age=9223372036854775807", g to "c=3; Max-Age=0", g to "d=4; Max-Age=-5")
        assertEquals(setOf("a=1", "b=2"), j.header(g)!!.split("; ").toSet())
        j.set(g, "a=1; Max-Age=0")
        assertEquals("b=2", j.header(g))
    }

    @Test fun securePrefixesAndSecureAndSameSiteNoneRules() {
        val http = "http://www.google.com/"
        val j = CookieJar()
        j.set(http, "s=1; Secure")                                   // Secure over http: refused
        j.set(g, "__Secure-a=1")                                      // prefix without Secure: refused
        j.set(g, "__Secure-b=1; Secure")                              // fine
        j.set(g, "__Host-c=1; Secure; Path=/; Domain=google.com")     // __Host- with Domain: refused
        j.set(g, "__Host-d=1; Secure")                                // __Host- without Path=/: refused
        j.set(g, "__Host-e=1; Secure; Path=/")                        // fine
        j.set(g, "n=1; SameSite=None")                                // None without Secure: refused
        j.set(g, "n2=1; SameSite=None; Secure")                       // fine
        assertEquals(setOf("__Secure-b", "__Host-e", "n2"), j.all().map { it.name }.toSet())
    }

    @Test fun domainAttributeMustCoverTheHost() {
        val j = CookieJar()
        j.set("https://www.google.com/", "a=1; Domain=evil.test")
        j.set("https://www.google.com/", "b=1; Domain=com")
        j.set("https://www.google.com/", "c=1; Domain=.google.com")
        j.set("https://accounts.google.com/", "d=1")
        assertEquals(setOf("c"), j.all().filter { !it.hostOnly }.map { it.name }.toSet())
        assertEquals("c=1", j.header("https://maps.google.com/"))
        assertEquals("c=1; d=1".split("; ").toSet(), j.header("https://accounts.google.com/")!!.split("; ").toSet())
    }

    @Test fun scriptCannotWriteOrReplaceHttpOnlyCookiesAndReplacementKeepsOrder() {
        val j = CookieJar()
        j.set(g, "a=1; Path=/; HttpOnly"); j.set(g, "b=1; Path=/")
        j.set(g, "a=2; Path=/", fromScript = true)       // refused
        j.set(g, "h=1; HttpOnly", fromScript = true)       // refused
        j.set(g, "a=3; Path=/; HttpOnly")                 // the server may
        assertEquals("a=3; b=1", j.header(g), "creation order, kept when a cookie is replaced")
    }

    @Test fun longerPathsComeFirstAndSameSiteDecidesCrossSiteSending() {
        val j = CookieJar()
        j.set(g, "root=1; Path=/"); j.set("https://www.google.com/a/b", "deep=1; Path=/a"); j.set(g, "strict=1; SameSite=Strict"); j.set(g, "none=1; SameSite=None; Secure")
        assertEquals("deep=1; root=1; strict=1; none=1", j.header("https://www.google.com/a/x"))
        assertEquals("root=1; none=1", j.header(g, site = CookieJar.Site.CROSS_NAVIGATION))
        assertEquals("none=1", j.header(g, site = CookieJar.Site.CROSS))
    }

    // ------------------------------------------------------------------ request shape
    private val seen = LinkedBlockingQueue<Map<String, String>>()
    private val pages = ConcurrentHashMap<String, String>()
    private val setCookies = ConcurrentHashMap<String, List<String>>()
    private lateinit var server: HttpServer
    private lateinit var base: String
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
    private val tabs = ArrayList<Tab>()

    @BeforeTest fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = java.util.concurrent.Executors.newCachedThreadPool()
        server.createContext("/") { ex ->
            val h = LinkedHashMap<String, String>(); for ((k, v) in ex.requestHeaders) h[k.lowercase()] = v.joinToString(", ")
            h[":method"] = ex.requestMethod; h[":path"] = ex.requestURI.toString()
            seen.add(h)
            val path = ex.requestURI.path
            setCookies[path]?.forEach { ex.responseHeaders.add("Set-Cookie", it) }
            if (path == "/redir") { ex.responseHeaders.add("Location", "/landing"); ex.sendResponseHeaders(302, -1); ex.close(); return@createContext }
            val b = (pages[path] ?: "<title>${path.removePrefix("/")}</title>").toByteArray()
            ex.responseHeaders.add("Content-Type", if (path.endsWith(".js")) "text/javascript" else "text/html")
            if (path == "/pol") ex.responseHeaders.add("Referrer-Policy", "no-referrer")
            ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
        }
        server.start(); base = "http://127.0.0.1:${server.address.port}"
    }
    @AfterTest fun stop() { tabs.forEach { it.close() }; server.stop(0) }

    private fun next(ms: Long = 8000): Map<String, String> = seen.poll(ms, TimeUnit.MILLISECONDS) ?: fail("no request arrived; logs=${logs.takeLast(5)}")
    private fun waitFor(ms: Long = 10000, what: String = "", cond: () -> Boolean) { val end = System.currentTimeMillis() + ms; while (!cond() && System.currentTimeMillis() < end) Thread.sleep(5); assertTrue(cond(), "timed out waiting for $what; logs=${logs.takeLast(6)}") }
    private fun tab(http: HttpClient = HttpClient().also { it.cacheEnabled = false }): Tab {
        val t = Tab(platform, http, object : TabListener {}); t.javascriptEnabled = true; t.deviceWidth = 412.0; t.deviceHeight = 800.0; tabs.add(t); return t
    }
    private fun open(t: Tab, path: String) { t.load("$base$path"); waitFor(what = "load of $path") { !t.loading && t.page.tree != null } }
    private fun el(t: Tab, id: String) = t.page.doc.getElementById(id) as Element

    @Test fun aTypedNavigationHasNoRefererAndIsMarkedAsFromTheUser() {
        val t = tab(); pages["/first"] = "<title>first</title>"
        open(t, "/first"); seen.clear()
        t.navigate("$base/typed?q=1")
        val h = next()
        assertNull(h["referer"], "an address-bar navigation must not send the previous page as Referer")
        assertEquals(listOf("none", "navigate", "?1", "document"), listOf("sec-fetch-site", "sec-fetch-mode", "sec-fetch-user", "sec-fetch-dest").map { h[it] })
        assertEquals("1", h["upgrade-insecure-requests"])
        assertEquals(HttpClient.NAVIGATION_ACCEPT, h["accept"])
        assertEquals("gzip, deflate, br", h["accept-encoding"])
        assertEquals("en-US,en;q=0.9", h["accept-language"])
        assertEquals(HttpClient.MOBILE_UA, h["user-agent"])
    }

    @Test fun aLinkTapSendsTheFullRefererOnSameOriginAndIsSameOriginUserActivated() {
        val t = tab(); pages["/page"] = "<title>p</title><a id=l href=\"/next?a=1\">go</a>"
        open(t, "/page?x=1#frag"); seen.clear()
        t.click(el(t, "l"))
        val h = next()
        assertEquals("$base/page?x=1", h["referer"], "same-origin: the full URL without the fragment")
        assertEquals(listOf("same-origin", "navigate", "?1", "document"), listOf("sec-fetch-site", "sec-fetch-mode", "sec-fetch-user", "sec-fetch-dest").map { h[it] })
        waitFor(what = "document.referrer") { t.page.referrer == "$base/page?x=1" }
    }

    @Test fun aScriptNavigationIsNotUserActivatedAndHistoryReloadsKeepTheReferer() {
        val t = tab(); pages["/s"] = "<title>s</title><script>setTimeout(function () { location.href = '/dest' }, 50)</script>"
        t.load("$base/s")
        assertEquals("/s", next()[":path"])
        val h = next()
        assertEquals("/dest", h[":path"]); assertNull(h["sec-fetch-user"]); assertEquals("same-origin", h["sec-fetch-site"]); assertEquals("$base/s", h["referer"])
        waitFor(what = "load") { !t.loading && t.page.tree != null && t.page.url.endsWith("/dest") }
        seen.clear(); t.reload()
        assertEquals("$base/s", next()["referer"], "a reload sends the same Referer again")
    }

    @Test fun aMetaOrHeaderReferrerPolicyIsHonouredAndNoreferrerLinksSendNone() {
        val t = tab(); pages["/pol"] = "<title>p</title><a id=l href=\"/x\">go</a>"; pages["/meta"] = "<meta name=referrer content=\"origin\"><a id=m href=\"/y\">go</a>"; pages["/nr"] = "<a id=n rel=noreferrer href=\"/z\">go</a>"
        open(t, "/pol"); seen.clear(); t.click(el(t, "l")); assertNull(next()["referer"], "Referrer-Policy: no-referrer")
        open(t, "/meta"); seen.clear(); t.click(el(t, "m")); assertEquals("$base/", next()["referer"], "meta referrer=origin sends the origin only")
        open(t, "/nr"); seen.clear(); t.click(el(t, "n")); next().let { assertNull(it["referer"]); assertEquals("same-origin", it["sec-fetch-site"]) }
    }

    @Test fun refererPolicyTable() {
        val from = "https://www.google.com/search?q=cat#top"; val same = "https://www.google.com/x"; val other = "https://example.org/y"; val http = "http://example.org/y"
        fun r(policy: String, to: String) = RequestPolicy.referer(from, to, policy)
        assertEquals("https://www.google.com/search?q=cat", r("", same))
        assertEquals("https://www.google.com/", r("", other), "cross-origin: the origin only")
        assertNull(r("", http), "https to http: nothing")
        assertEquals("https://www.google.com/", RequestPolicy.referer("https://u:p@www.google.com/a", other))
        assertEquals("https://www.google.com/a", RequestPolicy.referer("https://u:p@www.google.com/a", same), "no credentials")
        assertNull(r("no-referrer", same)); assertNull(r("same-origin", other)); assertEquals("https://www.google.com/", r("origin", same))
        assertEquals(from.substringBefore('#'), r("unsafe-url", http)); assertEquals(from.substringBefore('#'), r("no-referrer-when-downgrade", other)); assertNull(r("no-referrer-when-downgrade", http))
        assertNull(RequestPolicy.referer("about:blank", other)); assertNull(RequestPolicy.referer(null, other))
        assertEquals("origin", RequestPolicy.parsePolicy("no-referrer, origin")); assertEquals("", RequestPolicy.parsePolicy("bogus"))
    }

    @Test fun subresourceHeaders() {
        val t = tab()
        pages["/doc"] = "<title>d</title><link rel=stylesheet href=/s.css><script src=/a.js></script><script>fetch('/api?x=1').then(function () {}); var x = new XMLHttpRequest(); x.open('POST', '/post'); x.send('a=b');</script>"
        t.load("$base/doc")
        val all = ArrayList<Map<String, String>>()
        waitFor(what = "5 requests") { seen.drainTo(all); all.size >= 5 }
        fun byPath(p: String) = all.first { it[":path"]!!.startsWith(p) }
        byPath("/doc").let { assertEquals("document", it["sec-fetch-dest"]) }
        byPath("/s.css").let { assertEquals(listOf("same-origin", "no-cors", "style", "$base/doc"), listOf(it["sec-fetch-site"], it["sec-fetch-mode"], it["sec-fetch-dest"], it["referer"])); assertEquals("text/css,*/*;q=0.1", it["accept"]); assertNull(it["origin"]); assertNull(it["upgrade-insecure-requests"]); assertNull(it["sec-fetch-user"]) }
        byPath("/a.js").let { assertEquals(listOf("same-origin", "no-cors", "script", "*/*"), listOf(it["sec-fetch-site"], it["sec-fetch-mode"], it["sec-fetch-dest"], it["accept"])) }
        byPath("/api").let { assertEquals(listOf("same-origin", "cors", "empty", "*/*", null), listOf(it["sec-fetch-site"], it["sec-fetch-mode"], it["sec-fetch-dest"], it["accept"], it["origin"])); assertEquals("$base/doc", it["referer"]) }
        byPath("/post").let { assertEquals(base, it["origin"], "POST carries Origin"); assertEquals("empty", it["sec-fetch-dest"]) }
    }

    @Test fun aPreflightCarriesNoCookies() {
        val j = HttpClient().also { it.cacheEnabled = false }
        j.cookies.set("$base/", "sid=secret; Path=/")
        val r = j.fetch(Request("$base/api", "OPTIONS", mapOf("Origin" to "https://other.test", "Access-Control-Request-Method" to "PUT"), null, "https://other.test/p", credentials = false))
        assertEquals(200, r.status)
        assertNull(next()["cookie"])
    }

    @Test fun cookiesSetOnARedirectAreSentOnTheNextHopAndOnLaterRequests() {
        setCookies["/redir"] = listOf("AEC=abc; Path=/; Max-Age=100; HttpOnly; SameSite=Lax")
        val t = tab(); t.load("$base/redir")
        assertNull(next()["cookie"]); assertEquals("AEC=abc", next()["cookie"])
        waitFor(what = "load") { !t.loading && t.page.tree != null }
        pages["/with-xhr"] = "<title>x</title><script>fetch('/xhr')</script>"
        seen.clear(); open(t, "/with-xhr")
        assertEquals("AEC=abc", next()["cookie"]); assertEquals("AEC=abc", next()["cookie"])
    }

    @Test fun clientHintsAreSentOnlyOverHttpsAndOnlyForAChromiumUserAgent() {
        val c = HttpClient()
        val nav = Request("https://www.google.com/", mode = "navigate", destination = "document", referrer = null)
        val h = c.requestHeaders(nav, nav.url, "GET", false, null, null)
        assertEquals("\"Chromium\";v=\"140\", \"Not=A?Brand\";v=\"24\", \"Palladium\";v=\"0\"", h["sec-ch-ua"])
        assertEquals("?1", h["sec-ch-ua-mobile"]); assertEquals("\"Android\"", h["sec-ch-ua-platform"])
        assertEquals(listOf("sec-ch-ua", "sec-ch-ua-mobile", "sec-ch-ua-platform", "Upgrade-Insecure-Requests", "User-Agent", "Accept"), h.keys.toList().take(6))
        assertEquals(listOf("Accept-Encoding", "Accept-Language"), h.keys.toList().takeLast(2))
        assertNull(c.requestHeaders(Request("http://example.test/", mode = "navigate", destination = "document"), "http://example.test/", "GET", false, null, null)["sec-ch-ua"])
        assertNull(c.requestHeaders(Request("http://example.test/", mode = "navigate", destination = "document"), "http://example.test/", "GET", false, null, null)["Sec-Fetch-Site"], "Sec-Fetch-* only to secure origins")
        c.userAgent = "Mozilla/5.0 (X11; Linux x86_64; rv:130.0) Gecko/20100101 Firefox/130.0"
        assertNull(c.requestHeaders(nav, nav.url, "GET", false, null, null)["sec-ch-ua"], "no hints for a UA that doesn't claim Chromium")
        c.userAgent = HttpClient.DESKTOP_UA
        assertEquals("?0", c.requestHeaders(nav, nav.url, "GET", false, null, null)["sec-ch-ua-mobile"])
    }

    @Test fun anOriginThatAsksWithAcceptChGetsTheHighEntropyHintsOnLaterRequestsOnly() {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val got = ConcurrentHashMap<String, Map<String, String>>()
        s.createContext("/") { ex ->
            got[ex.requestURI.path] = ex.requestHeaders.entries.associate { it.key.lowercase() to it.value.joinToString() }
            ex.responseHeaders.add("Accept-CH", "Sec-CH-UA-Platform-Version, Sec-CH-UA-Full-Version-List, Sec-CH-Prefers-Color-Scheme, Downlink, RTT, Sec-CH-UA-Model")
            ex.sendResponseHeaders(200, -1); ex.close()
        }
        s.start()
        try {
            val c = HttpClient().also { it.cacheEnabled = false; it.platformVersion = "14.0.0"; it.prefersDark = true }
            val u = "http://127.0.0.1:${s.address.port}"
            c.fetch(Request("$u/one", mode = "navigate", destination = "document")); c.fetch(Request("$u/two", referrer = "$u/one"))
            assertNull(got["/one"]!!["sec-ch-ua-platform-version"], "nothing is sent before the origin asked")
            assertEquals(setOf("\"14.0.0\"", "dark", "\"\""), setOf(got["/two"]!!["sec-ch-ua-platform-version"], got["/two"]!!["sec-ch-prefers-color-scheme"], got["/two"]!!["sec-ch-ua-model"]))
            assertTrue(got["/two"]!!["sec-ch-ua-full-version-list"]!!.contains("\"Chromium\";v=\"140.0.0.0\""))
            assertNull(got["/two"]!!["downlink"], "network quality is not made up")
        } finally { s.stop(0) }
    }

    @Test fun postRedirectedToGetDropsTheBodyHeadersAndFormPostsCarryOrigin() {
        val c = HttpClient()
        val post = Request("$base/p", "POST", mapOf("Content-Type" to "application/x-www-form-urlencoded"), "a=b".toByteArray(), "$base/form", mode = "navigate", destination = "document")
        assertEquals(base, c.requestHeaders(post, post.url, "POST", false, null, null)["Origin"])
        val after = c.requestHeaders(post, post.url, "GET", true, null, null)
        assertNull(after["Content-Type"]); assertNull(after["Origin"])
    }

    @Test fun theBytesOnTheWireKeepTheHeaderCasingAndTheOrderWeAsked() {
        val ss = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        val raw = java.util.concurrent.atomic.AtomicReference("")
        val th = Thread { ss.accept().use { c -> val buf = ByteArray(8192); val n = c.getInputStream().read(buf); raw.set(String(buf, 0, n)); c.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray()) } }
        th.start()
        val url = "http://127.0.0.1:${ss.localPort}/search?q=cat"
        HttpClient().also { it.cacheEnabled = false; it.cookies.set(url, "NID=1; Path=/") }.fetch(Request(url, mode = "navigate", destination = "document", referrer = null, userActivated = true))
        th.join(5000); ss.close()
        val names = raw.get().lines().drop(1).takeWhile { it.isNotEmpty() }.map { it.substringBefore(':') }
        println("RAW REQUEST:\n" + raw.get().replace("\r\n", "\n"))
        assertTrue(raw.get().startsWith("GET /search?q=cat HTTP/1.1\r\n"))
        val order = listOf("Upgrade-Insecure-Requests", "User-Agent", "Accept", "Sec-Fetch-Site", "Sec-Fetch-Mode", "Sec-Fetch-User", "Sec-Fetch-Dest", "Accept-Encoding", "Accept-Language", "Cookie")
        val at = order.map { n -> names.indexOf(n).also { assertTrue(it >= 0, "$n missing in $names") } }
        assertEquals(at.sorted(), at, "headers keep the order they were set in: $names")
    }

    @Test fun aPostWithoutABodyStillSendsContentLengthZero() {
        val ss = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        val raw = java.util.concurrent.atomic.AtomicReference("")
        val th = Thread { ss.accept().use { c -> val buf = ByteArray(8192); val n = c.getInputStream().read(buf); raw.set(String(buf, 0, n)); c.getOutputStream().write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n".toByteArray()) } }
        th.start()
        val r = HttpClient().also { it.cacheEnabled = false }.fetch(Request("http://127.0.0.1:${ss.localPort}/gen_204?x=1", method = "POST", body = null))
        th.join(5000); ss.close()
        assertEquals(204, r.status)
        assertTrue(raw.get().startsWith("POST /gen_204?x=1 HTTP/1.1\r\n"), raw.get())
        assertTrue(raw.get().lines().any { it.equals("Content-Length: 0", ignoreCase = true) }, "a bodiless POST must say Content-Length: 0 (servers answer 411 otherwise):\n" + raw.get())
    }

    @Test fun siteAndAcceptLanguageHelpers() {
        assertEquals("example.co.uk", RequestPolicy.registrableDomain("www.example.co.uk")); assertEquals("google.com", RequestPolicy.registrableDomain("accounts.google.com"))
        assertEquals("a.github.io", RequestPolicy.registrableDomain("x.a.github.io")); assertEquals("127.0.0.1", RequestPolicy.registrableDomain("127.0.0.1"))
        assertEquals("same-site", RequestPolicy.fetchSite("https://www.google.com/", "https://accounts.google.com/x")); assertEquals("cross-site", RequestPolicy.fetchSite("https://www.google.com/", "https://www.gstatic.com/x"))
        assertEquals("cross-site", RequestPolicy.fetchSite("https://www.google.com/", "https://www.google.co.kr/")); assertEquals("none", RequestPolicy.fetchSite(null, "https://a.test/"))
        assertEquals("ko-KR,ko;q=0.9,en-US;q=0.8,en;q=0.7", HttpClient.acceptLanguageFor(listOf("ko-KR")))
        assertEquals("en-US,en;q=0.9", HttpClient.acceptLanguageFor(listOf("en-US"))); assertEquals("en-GB,en;q=0.9", HttpClient.acceptLanguageFor(listOf("en-GB")))
        assertEquals("fr-FR,fr;q=0.9,de;q=0.8,en-US;q=0.7,en;q=0.6", HttpClient.acceptLanguageFor(listOf("fr-FR", "de")))
        // Android's tags with Unicode extensions (the phone's was en-US-u-fw-sun-mu-celsius, ko-KR) are sent as plain languages, as Chromium does
        assertEquals("en-US,en;q=0.9,ko-KR;q=0.8,ko;q=0.7", HttpClient.acceptLanguageFor(listOf("en-US-u-fw-sun-mu-celsius", "ko-KR")))
        assertEquals("zh-Hant-TW,zh;q=0.9,en-US;q=0.8,en;q=0.7", HttpClient.acceptLanguageFor(listOf("zh-Hant-TW-u-ca-roc", "zh-Hant-TW-x-private")))
    }

    @Test fun brotliBodiesAreDecodedWhenTheServerChoosesThem() {
        val br = UnusualTrafficTest::class.java.getResourceAsStream("/brotli/text1k-q11-w16.br")!!.readBytes()
        val raw = UnusualTrafficTest::class.java.getResourceAsStream("/brotli/text1k.raw")!!.readBytes()
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var sentAE = ""
        s.createContext("/") { ex -> sentAE = ex.requestHeaders.getFirst("Accept-Encoding"); ex.responseHeaders.add("Content-Encoding", "br"); ex.responseHeaders.add("Content-Type", "text/plain"); ex.sendResponseHeaders(200, br.size.toLong()); ex.responseBody.use { it.write(br) } }
        s.start()
        try {
            val r = HttpClient().also { it.cacheEnabled = false }.fetch(Request("http://127.0.0.1:${s.address.port}/"))
            assertTrue("br" in sentAE.split(", "))
            assertContentEquals(raw, r.body)
        } finally { s.stop(0) }
    }

    // ------------------------------------------------------------------ what scripts can read
    @Test fun isTrustedIsTrueForTheUsersInputAndFalseForScripts() {
        pages["/t"] = "<!doctype html><title>t</title><body><form id=f action=/search><input id=q name=q><button id=go type=submit>Go</button></form><a id=l href='/x'>x</a><script>window.ev = [];" +
            "['focus', 'input', 'keydown', 'keypress', 'keyup', 'change', 'click'].forEach(function (t) { document.addEventListener(t, function (e) { window.ev.push(t + '=' + e.isTrusted) }, true) });" +
            "document.getElementById('l').addEventListener('click', function (e) { e.preventDefault() });</script></body>"
        val t = tab(); open(t, "/t"); seen.clear()
        t.typeInto(el(t, "q"), "cat")
        t.pressKey(el(t, "q"), "Enter", "Enter", 13) { }
        t.click(el(t, "l"))
        fun events(): String {
            t.page.doc.documentElement!!.removeAttribute("data-ev")
            t.page.evalHarness("document.documentElement.setAttribute('data-ev', window.ev.join(' '))")
            waitFor(what = "events") { t.page.doc.documentElement!!.hasAttribute("data-ev") }
            return t.page.doc.documentElement!!.getAttribute("data-ev")!!
        }
        waitFor(what = "keyup") { events().contains("keyup") }
        val got = events().split(' ')
        for (e in listOf("input=true", "keydown=true", "keypress=true", "keyup=true", "click=true")) assertTrue(e in got, "$e in $got")
        assertTrue(got.none { it.endsWith("=false") }, "nothing made for the user's input is untrusted: $got")
        val o = PageRun.lines("var e = new Event('x'); print(e.isTrusted); var r = []; document.addEventListener('click', function (ev) { r.push(ev.isTrusted) }); document.body.appendChild(document.createElement('a')).click(); document.dispatchEvent(new MouseEvent('click')); print(r.join(','));")
        assertEquals(listOf("false", "false,false"), o)
    }

    @Test fun navigatorLooksLikeTheBrowserTheUserAgentSays() {
        val o = PageRun.lines("""
            print(navigator.webdriver); print(navigator.cookieEnabled); print(navigator.language + ' ' + navigator.languages.join('/'));
            print(navigator.platform); print(navigator.userAgent.indexOf('Palladium/') > 0 ? 'ua' : 'no token'); print(navigator.vendor);
            var d = navigator.userAgentData; print(d.mobile + ' ' + d.platform + ' ' + d.brands.map(function (b) { return b.brand + '/' + b.version }).join(','));
            print(typeof navigator.hardwareConcurrency + ' ' + typeof navigator.deviceMemory + ' ' + navigator.plugins.length + ' ' + (new Intl.DateTimeFormat().resolvedOptions().timeZone.length > 0));
            d.getHighEntropyValues(['platformVersion', 'uaFullVersion']).then(function (v) { print(v.platformVersion + ' ' + v.uaFullVersion + ' ' + v.platform) });
            print(document.hidden + ' ' + document.visibilityState + ' ' + (performance.now() >= 0) + ' ' + /Chrome\/(\d+)/.exec(navigator.userAgent)[1]);
        """)
        assertEquals(listOf("false", "true", "en-US en-US/en", "Linux armv8l", "ua", "Google Inc.", "true Android Chromium/140,Not=A?Brand/24,Palladium/0",
            "number number 0 true", "false visible true 140", "10.0.0 140.0.0.0 Android"), o)
    }

    @Test fun viewportNumbersAgreeWithEachOther() {
        // the tablet of the report: 1385 x 764 physical pixels at 2.125 are 652 x 360 CSS pixels; Google's biw/bih (652 x 360) were the correct CSS viewport
        val p = Page(platform, HttpClient()).also { q -> q.javascriptEnabled = true; q.deviceWidth = 1385 / 2.125; q.deviceHeight = 764 / 2.125; q.devicePixelRatio = 2.125 }.also { q ->
            q.loadHtml("<!doctype html><html><head><meta name=viewport content=\"width=device-width, initial-scale=1\"></head><body><script>document.documentElement.setAttribute('data-v', [innerWidth, innerHeight, outerWidth, outerHeight, devicePixelRatio, screen.width, screen.height, document.documentElement.clientWidth, visualViewport.width, matchMedia('(min-width: 652px)').matches].join(' '))</script></body></html>", "https://example.test/")
        }
        val v = p.doc.documentElement!!.getAttribute("data-v")!!.split(' ')
        // window and screen sizes are whole numbers (Chrome's long attributes; YouTube sends them as int32), the visual viewport's are exact
        assertEquals(listOf("652", "360"), v.take(2))
        assertEquals(v[0], v[2]); assertEquals(v[1], v[3]); assertEquals("2.125", v[4]); assertEquals(v[0], v[5]); assertEquals(v[1], v[6]); assertEquals(v[0], v[7]); assertEquals("651.7647058823529", v[8])
    }
}
