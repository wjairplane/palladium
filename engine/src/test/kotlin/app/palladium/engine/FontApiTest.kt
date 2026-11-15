package app.palladium.engine

import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Timeout
import java.net.InetSocketAddress
import kotlin.test.*

/** `document.fonts` and `FontFace` against a page with a local font server. */
@Timeout(90)
class FontApiTest {
    private val measurer = WebFontPageTest.SfntMeasurer()
    private val logs = java.util.Collections.synchronizedList(ArrayList<String>())
    private val platform = object : Platform {
        override val measurer = this@FontApiTest.measurer
        override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? = null
        override fun log(msg: String) { logs.add(msg) }
    }
    private val servers = ArrayList<HttpServer>()
    private val pages = ArrayList<Page>()
    @AfterTest fun stop() { pages.forEach { it.shutdown() }; servers.forEach { it.stop(0) } }
    private fun res(n: String) = FontApiTest::class.java.getResourceAsStream("/fonts/$n")!!.readBytes()

    private fun server(): String {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.executor = java.util.concurrent.Executors.newCachedThreadPool()
        s.createContext("/") { ex ->
            val body = try { res(ex.requestURI.path.removePrefix("/f/")) } catch (e: Exception) { null }
            if (body == null) ex.sendResponseHeaders(404, -1) else { ex.responseHeaders.add("Content-Type", "font/woff2"); ex.sendResponseHeaders(200, body.size.toLong()); ex.responseBody.write(body) }
            ex.close()
        }
        s.start(); servers.add(s); return "http://127.0.0.1:${s.address.port}"
    }

    /** Runs [script] (which calls `done()` once it has pushed its results with `out.push`) in a live page; returns the results. */
    private fun run(script: String, head: String = "", body: String = ""): List<String> {
        val base = server()
        val html = "<!doctype html><html><head><style>$head</style></head><body>$body<script>var out = []; function done() { document.documentElement.setAttribute('data-out', out.join('|')); }\n" +
            "window.addEventListener('error', function (e) { out.push('ERR ' + e.message); done(); });\ntry { $script } catch (e) { out.push('THROW ' + e); done(); }</script></body></html>"
        val p = Page(platform, HttpClient()).also { pages.add(it); it.javascriptEnabled = true; it.liveScripts = true }
        p.loadHtml(html, "$base/index.html"); p.startTimers()
        val end = System.currentTimeMillis() + 30000
        while (p.doc.documentElement?.getAttribute("data-out") == null) { if (System.currentTimeMillis() > end) fail("timed out; logs ${logs.takeLast(8)}"); Thread.sleep(20) }
        return p.doc.documentElement!!.getAttribute("data-out")!!.split('|')
    }

    @Test fun fontFaceFromSourceLoadsAndIsUsedAfterAdd() {
        val r = run("""
            var f = new FontFace('Dyn', 'url(/f/dejavu-sub.g.woff2) format("woff2")', { weight: '700', unicodeRange: 'U+0-FF' });
            out.push(f.family, f.status, f.weight, f.unicodeRange, f.style);
            document.fonts.add(f);
            out.push(document.fonts.size, document.fonts.has(f), document.fonts.check('16px Dyn'));
            f.load().then(function (x) {
              out.push(x === f, f.status, document.fonts.check('bold 16px Dyn'), document.fonts.status);
              return f.loaded;
            }).then(function (x) { out.push(x === f); return document.fonts.ready; }).then(function (s) { out.push(s === document.fonts); done(); }, function (e) { out.push('REJ ' + e); done(); });
        """)
        assertEquals(listOf("Dyn", "unloaded", "700", "U+0-FF", "normal", "1", "true", "false"), r.take(8).map { it.replace(".0", "") }.let { listOf(it[0], it[1], it[2], it[3], it[4], it[5], it[6], it[7]) })
        assertEquals(listOf("true", "loaded", "true"), r.subList(8, 11))
        assertEquals(listOf("true", "true"), r.takeLast(2))
    }

    @Test fun aFaceAddedByAScriptChangesTheLayout() {
        val r = run("""
            var el = document.getElementById('t');
            var before = el.getBoundingClientRect().width;
            var f = new FontFace('Late', 'url(/f/dejavu-sub.g.woff2)'); document.fonts.add(f);
            f.load().then(function () { return document.fonts.ready; }).then(function () {
              setTimeout(function () { out.push(before, el.getBoundingClientRect().width); done(); }, 200);
            });
        """, head = "#t { display: inline-block; font-size: 20px; font-family: Late, sans-serif }", body = "<span id=t>Hamburgefonts</span>")
        assertEquals(104.0, r[0].toDouble()); assertNotEquals(104.0, r[1].toDouble())
    }

    @Test fun checkAndLoadForCssDeclaredFaces() {
        val r = run("""
            out.push(document.fonts.check('16px A'), document.fonts.check('16px Nope'), document.fonts.size);
            document.fonts.load('16px A', 'abc').then(function (l) {
              out.push(l.length, l[0].family, l[0].status, document.fonts.check('16px A', 'abc'));
              return document.fonts.load('16px A', '中');
            }).then(function (l) { out.push('cjk:' + l.length); done(); }, function (e) { out.push('REJ ' + e); done(); });
        """, head = "@font-face { font-family: A; src: url(/f/dejavu-sub.g.woff2); unicode-range: U+0-FF }")
        assertEquals(listOf("false", "true", "1", "1", "A", "loaded", "true", "cjk:0"), r.map { it.replace(".0", "") })
    }

    @Test fun fontFaceFromBinaryData() {
        val r = run("""
            fetch('/f/dejavu-sub.g.woff2').then(function (x) { return x.arrayBuffer(); }).then(function (buf) {
              var f = new FontFace('Bin', buf); out.push(f.status === 'loading' || f.status === 'loaded');
              return f.loaded.then(function () { out.push(f.status); document.fonts.add(f); out.push(document.fonts.check('12px Bin')); done(); });
            }).catch(function (e) { out.push('REJ ' + e); done(); });
        """)
        assertEquals(listOf("true", "loaded", "true"), r)
    }

    @Test fun invalidFacesAndSets() {
        val r = run("""
            var f = new FontFace('Bad', 'this is not a src');
            out.push(f.status);
            f.loaded.catch(function (e) { out.push('loaded:' + e.name); return f.load(); }).catch(function (e) { out.push('load:' + e.name); });
            try { document.fonts.add(f); } catch (e) { out.push('add:' + e.name); }
            try { document.fonts.check('nonsense'); } catch (e) { out.push('check:' + e.name); }
            document.fonts.load('???').catch(function (e) { out.push('fl:' + e.name); });
            var g = new FontFace('Missing', 'url(/f/not-there.woff2)');
            document.fonts.add(g);
            g.load().catch(function (e) { out.push('net:' + e.name + ':' + g.status); setTimeout(done, 50); });
        """)
        assertEquals(listOf("error", "add:InvalidModificationError", "check:SyntaxError"), r.take(3))
        assertTrue("loaded:SyntaxError" in r && "load:SyntaxError" in r && "fl:SyntaxError" in r && "net:NetworkError:error" in r, r.toString())
    }

    @Test fun loadingEventsAndIteration() {
        val r = run("""
            var ev = [];
            document.fonts.addEventListener('loading', function () { ev.push('loading'); });
            document.fonts.addEventListener('loadingdone', function (e) { ev.push('done:' + e.fontfaces.length); });
            document.fonts.onloadingerror = function () { ev.push('error'); };
            var f = new FontFace('Ev', 'url(/f/dejavu-sub.g.woff2)'); document.fonts.add(f);
            out.push(Array.from(document.fonts).length, [...document.fonts.values()][0] === f);
            var n = 0; document.fonts.forEach(function (x) { n++; }); out.push(n);
            f.load().then(function () { return document.fonts.ready; }).then(function () { setTimeout(function () { out.push(ev.join(',')); out.push(document.fonts.delete(f), document.fonts.size); done(); }, 100); });
        """)
        assertEquals(listOf("1", "true", "1"), r.take(3).map { it.replace(".0", "") })
        assertEquals("loading,done:1", r[3]); assertEquals(listOf("true", "0"), r.drop(4).map { it.replace(".0", "") })
    }
}
