package app.palladium.engine

import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Timeout
import java.net.InetSocketAddress
import kotlin.test.*

/**
 * `<link rel=stylesheet>` elements that scripts insert fire `load` (or `error`) when the sheet is in, as in a browser. Vite's preload
 * helper (`__vitePreload`, behind every `import()` of a route on nytimes.com) awaits those events before it imports the route's module;
 * without them the page's React tree stayed suspended forever and only the server-rendered fragments showed.
 */
@Timeout(60)
class LinkLoadEventsTest {
    private val platform = object : Platform {
        override val measurer = object : TextMeasurer {
            override fun width(text: String, font: FontSpec): Double = text.length * 8.0
            override fun ascent(font: FontSpec) = 12.0
            override fun descent(font: FontSpec) = 4.0
        }
        override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? = null
        override fun log(msg: String) {}
    }
    private val servers = ArrayList<HttpServer>()
    private val pages = ArrayList<Page>()
    @AfterTest fun stop() { pages.forEach { it.shutdown() }; servers.forEach { it.stop(0) } }

    private fun server(): String {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.executor = java.util.concurrent.Executors.newCachedThreadPool()
        s.createContext("/") { ex ->
            try {
                val path = ex.requestURI.path
                if (path.startsWith("/slow")) Thread.sleep(200)
                if (path.startsWith("/missing")) ex.sendResponseHeaders(404, -1)
                else { val b = ".x { color: red }".toByteArray(); ex.responseHeaders.add("Content-Type", "text/css"); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.write(b) }
            } catch (e: Exception) {} finally { ex.close() }
        }
        s.start(); servers.add(s)
        return "http://127.0.0.1:${s.address.port}"
    }

    private fun page(base: String, body: String, live: Boolean): Page = Page(platform, HttpClient().also { it.cacheEnabled = false }).also { p ->
        pages.add(p); p.javascriptEnabled = true; p.liveScripts = live
        p.loadHtml("<head><title></title></head><body>$body</body>", "$base/index.html")
    }
    private fun title(p: Page) = p.doc.getElementsByTagName("title").firstOrNull()?.textContent ?: ""
    private fun waitFor(ms: Long = 8000, cond: () -> Boolean) { val end = System.currentTimeMillis() + ms; while (!cond() && System.currentTimeMillis() < end) Thread.sleep(10) }

    private val script = """
        <script>
        var ev = [];
        function add(href, rel) {
          var l = document.createElement('link'); l.rel = rel || 'stylesheet'; l.href = href;
          l.addEventListener('load', function () { ev.push('load ' + href); done(); });
          l.addEventListener('error', function () { ev.push('error ' + href); done(); });
          document.head.appendChild(l);
        }
        function done() { document.title = ev.slice().sort().join(',') + ';' + ev.length; }
        add('/a.css'); add('/slow.css'); add('/missing.css'); add('/a.css');
        </script>"""

    @Test fun scriptInsertedStylesheetLinksFireLoadAndError() {
        val p = page(server(), script, live = true)
        waitFor { title(p).endsWith(";4") }
        assertEquals("error /missing.css,load /a.css,load /a.css,load /slow.css;4", title(p))
    }

    @Test fun aSheetThatWasAlreadyFetchedStillFiresLoadForALaterLink() {
        val p = page(server(), "<script>var ev = [];" +
            "function add(cb) { var l = document.createElement('link'); l.rel = 'stylesheet'; l.href = '/a.css'; l.onload = cb; document.head.appendChild(l); }" +
            "add(function () { ev.push('first'); add(function () { ev.push('second'); document.title = ev.join(','); }); });</script>", live = true)
        waitFor { title(p).isNotEmpty() }
        assertEquals("first,second", title(p))
    }

    @Test fun theViteStylePreloadHelperGetsToImportTheRouteModule() {
        // the shape of NYT's `preload-helper` chunk: a promise per CSS link that settles on its load/error, then the import
        val p = page(server(), """
            <script>
            var promises = ['/a.css', '/slow.css'].map(function (href) {
              var l = document.createElement('link'); l.rel = 'stylesheet'; l.href = href; document.head.appendChild(l);
              return new Promise(function (res, rej) { l.addEventListener('load', res); l.addEventListener('error', function () { rej(new Error('css')); }); });
            });
            Promise.all(promises).then(function () { document.title = 'imported'; }, function (e) { document.title = 'failed ' + e.message; });
            </script>""", live = true)
        waitFor { title(p).isNotEmpty() }
        assertEquals("imported", title(p))
    }

    @Test fun linksThatAreNotStylesheetsOrNotConnectedStayQuiet() {
        val p = page(server(), """
            <script>
            var n = 0; function bump() { n++; document.title = 'events ' + n; }
            var a = document.createElement('link'); a.rel = 'stylesheet'; a.href = '/a.css'; a.onload = bump; a.onerror = bump;   // never inserted
            var b = document.createElement('link'); b.rel = 'alternate stylesheet'; b.href = '/a.css'; b.onload = bump; b.onerror = bump; document.head.appendChild(b);
            var c = document.createElement('link'); c.rel = 'icon'; c.href = '/a.css'; c.onload = bump; c.onerror = bump; document.head.appendChild(c);
            var d = document.createElement('link'); d.rel = 'stylesheet'; d.onload = bump; d.onerror = bump; document.head.appendChild(d);   // no href
            var e = document.createElement('link'); e.rel = 'stylesheet'; e.href = '/slow.css'; e.onload = function () { document.title = 'only ' + n; }; document.head.appendChild(e);
            </script>""", live = true)
        waitFor { title(p).startsWith("only") }
        assertEquals("only 0", title(p))
    }

    @Test fun settingHrefOnAnInsertedLinkAsksForTheSheetThen() {
        val p = page(server(), """
            <script>
            var l = document.createElement('link'); l.rel = 'stylesheet'; l.onload = function () { document.title = 'loaded ' + l.getAttribute('href'); };
            document.head.appendChild(l); setTimeout(function () { l.href = '/a.css'; }, 50);
            </script>""", live = true)
        waitFor { title(p).startsWith("loaded") }
        assertEquals("loaded /a.css", title(p))
    }
}
