package app.palladium.engine

import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import kotlin.test.*

/** What pages (ad stacks, consent managers, analytics) read from `window` and `navigator` before they run: found missing on bbc.com/news and timeanddate.com. */
class WindowGlobalsTest {
    private val platform = object : Platform {
        override val measurer = object : TextMeasurer {
            override fun width(text: String, font: FontSpec): Double = text.length * 8.0
            override fun ascent(font: FontSpec) = 12.0
            override fun descent(font: FontSpec) = 4.0
        }
        override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? = null
    }
    private fun page(html: String, http: HttpClient = HttpClient(), url: String = "https://example.test/a/b?q=1#h") = Page(platform, http).also { it.javascriptEnabled = true; it.loadHtml(html, url) }
    private fun result(script: String, http: HttpClient = HttpClient()): String {
        val p = page("<head></head><body><script>try { document.title = [$script].join('|') } catch (e) { document.title = 'ERR ' + e }</script></body>", http)
        return p.doc.getElementsByTagName("title").firstOrNull()?.textContent ?: p.title
    }

    @Test fun aTopLevelWindowIsItsOwnParentTopAndFrames() {
        assertEquals("true|true|true|true|0|undefined|undefined|null|null|false|true",
            result("window.top === window, window.parent === window, window.frames === window, window.self === window, window.length, String(window.frames['__pb_locator__']), String(window[0]), String(window.opener), String(window.frameElement), window.closed, window.top.location == window.self.location"))
        // prebid's lookup of a named frame and dotmetrics' top check
        assertEquals("false|1", result("(function (win) { try { return !!win.frames['__pb_locator__'] } catch (e) { return 'ERR' } })(window), (window.top.location == window.self.location ? 1 : 2)"))
    }

    @Test fun windowOriginNameAndSecureContext() {
        assertEquals("https://example.test|true||x", result("origin, isSecureContext, name, (name = 'x', name)"))
    }

    @Test fun performanceTimelineHasMarksMeasuresAndANavigationEntry() {
        assertEquals("function|1|mark|2|measure|true|navigation|0|true", result(
            "typeof performance.getEntriesByType, (performance.mark('a'), performance.getEntriesByType('mark').length), performance.getEntriesByName('a')[0].entryType, " +
                "(performance.mark('b'), performance.getEntriesByType('mark').length), performance.measure('m', 'a', 'b').entryType, performance.getEntriesByName('m', 'measure')[0].duration >= 0, " +
                "performance.getEntriesByType('navigation')[0].entryType, (performance.clearMarks(), performance.getEntriesByType('mark').length), typeof performance.timing.navigationStart === 'number'"))
        assertEquals("ERR", result("(function () { try { performance.measure('x', 'nope') } catch (e) { return 'ERR' } })()"))
    }

    @Test fun postMessageDeliversAMessageEventToTheWindowAfterTheCurrentTask() {
        val p = page("<body><script>var log = []; window.addEventListener('message', function (e) { log.push(e.data.n + ':' + (e.source === window) + ':' + e.origin); document.title = log.join(',') });" +
            "window.postMessage({n: 1}, '*'); log.push('sync'); window.postMessage({n: 2}, 'https://other.test'); window.postMessage({n: 3}, window.location.origin); document.title = 'sync';</script>")
        assertEquals("sync,1:true:https://example.test,3:true:https://example.test", p.title)   // the one for another origin is dropped
    }

    @Test fun sendBeaconPostsThroughFetchAndNavigatorHasTheCommonFields() {
        assertEquals("function|true|false|true|string", result("typeof navigator.sendBeacon, navigator.onLine, navigator.webdriver, navigator.hardwareConcurrency >= 1, typeof navigator.vendor"))
        // without a network the beacon is queued and not an error
        assertEquals("true", result("navigator.sendBeacon('data:text/plain,x', 'payload')"))
    }

    @Test fun storageWorksAsPropertiesAndMethodsAndIsPerOriginAndTab() {
        val http = HttpClient()
        assertEquals("v1|v1|2|a,b|true|null|undefined|2|1", result(
            "(localStorage.a = 'v1', localStorage.getItem('a')), localStorage['a'], (localStorage.setItem('b', 2), localStorage.length), Object.keys(localStorage), 'a' in localStorage, " +
                "(delete localStorage.a, String(localStorage.getItem('a'))), String(localStorage.a), localStorage.b, localStorage.length", http))
        // the same origin on another page sees it; sessionStorage belongs to the page (a tab shares one between its pages)
        assertEquals("2|null", result("localStorage.getItem('b'), String(sessionStorage.getItem('b'))", http))
        // prototype members win over keys; other origins and other clients (private tabs) see nothing
        assertEquals("function|1", result("(localStorage.setItem('getItem', 'x'), typeof localStorage.getItem), localStorage.length", HttpClient()))
        val other = page("<body><script>document.title = String(localStorage.getItem('b'))</script>", http, "https://elsewhere.test/")
        assertEquals("null", other.title)
        val fresh = page("<body><script>document.title = String(localStorage.getItem('b'))</script>", HttpClient())
        assertEquals("null", fresh.title)
    }

    @Test fun storageQuotaThrowsAndKeepsTheOldValue() {
        assertEquals("true|ok", result("(function () { var big = new Array(2 * 1024 * 1024).join('x'); localStorage.setItem('a', big); localStorage.setItem('b', big); try { localStorage.setItem('c', big) } catch (e) { return String(e).indexOf('QuotaExceededError') >= 0 } })(), localStorage.getItem('a') && localStorage.getItem('b') ? 'ok' : 'lost'"))
    }

    @Test fun innerHtmlOfAScriptIsItsCodeNotMarkup() {
        // a `<` in code (a loop condition) used to start a tag and swallow the code; the ad stack's TCF stub is injected this way
        val p = page("<body><script>var o = document.createElement('script'); o.innerHTML = 'window.sum = 0; for (var i = 0; i<4; i++) window.sum += i; document.title = \"sum \" + window.sum'; document.head.appendChild(o);</script>")
        assertEquals("sum 6", p.title)
        assertEquals("a<b|x &amp;amp; y|<i>t</i>", result("(s = document.createElement('style'), s.innerHTML = 'a<b', s.textContent), (t = document.createElement('textarea'), t.innerHTML = 'x &amp;amp; y', t.innerHTML), (d = document.createElement('div'), d.innerHTML = '<i>t</i>', d.innerHTML)"))
    }

    @Test fun documentTypeInterfaceExists() {
        assertEquals("function|false", result("typeof DocumentType, document.body instanceof DocumentType"))
    }

    @Test fun aTabsPagesShareSessionStorageByOrigin() {
        val http = HttpClient()
        val session = app.palladium.engine.net.WebStorage()
        fun load(js: String, url: String) = Page(platform, http).also { it.sessionStorage = session; it.javascriptEnabled = true; it.loadHtml("<body><script>document.title = $js</script>", url) }.title
        assertEquals("1", load("(sessionStorage.setItem('k', 1), sessionStorage.length)", "https://a.test/one"))
        assertEquals("1", load("sessionStorage.getItem('k')", "https://a.test/two"))   // another page of the tab, same origin
        assertEquals("null", load("String(sessionStorage.getItem('k'))", "https://b.test/"))   // another origin
        assertEquals("null", Page(platform, http).also { it.javascriptEnabled = true; it.loadHtml("<body><script>document.title = String(sessionStorage.getItem('k'))</script>", "https://a.test/one") }.title)   // another tab
    }
}
