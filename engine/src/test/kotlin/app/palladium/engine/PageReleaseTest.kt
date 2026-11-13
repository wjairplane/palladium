package app.palladium.engine

import app.palladium.engine.browser.Tab
import app.palladium.engine.js.CompiledScripts
import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import org.junit.jupiter.api.Timeout
import java.lang.ref.WeakReference
import kotlin.test.*

/** A page that has been navigated away from or shut down must be garbage once nothing shows it: no static cache may keep its realm, document or render tree. */
@Timeout(120)
class PageReleaseTest {
    private val platform = object : Platform {
        override val measurer = object : TextMeasurer {
            override fun width(text: String, font: FontSpec): Double = text.length * 8.0
            override fun ascent(font: FontSpec) = 12.0
            override fun descent(font: FontSpec) = 4.0
        }
        override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? = null
    }
    // touches everything that keeps per-realm state: string and regexp iterators, closures, listeners, timers, promises, style objects, class lists
    private val html = """<!doctype html><title>t</title><style>p{color:red}</style><body><p id=a class=x>hello world</p><script>
        var out = []; for (var ch of 'abc') out.push(ch);
        for (var m of 'a1b2'.matchAll(/\d/g)) out.push(m[0]);
        document.getElementById('a').addEventListener('click', function () { out.push(1) });
        document.getElementById('a').style.color = 'blue'; document.getElementById('a').classList.add('y');
        getComputedStyle(document.getElementById('a')).color;
        Promise.resolve(1).then(function (v) { out.push(v) }); setTimeout(function () { out.push(2) }, 10);
        document.title = out.join(',');
        </script>"""

    private fun gcUntil(refs: List<WeakReference<*>>): Boolean {
        repeat(20) { System.gc(); if (refs.all { it.get() == null }) return true; Thread.sleep(50) }
        return false
    }

    private fun load(): List<WeakReference<*>> {
        val p = Page(platform, HttpClient()).also { it.javascriptEnabled = true }
        p.loadHtml(html, "https://example.test/")
        val tree = p.ensureLayout()
        assertEquals("a,b,c,1,2", p.doc.getElementsByTagName("title").first().textContent)   // the script really ran
        val refs = listOf(WeakReference(p), WeakReference(p.doc), WeakReference(tree))
        p.shutdown()
        return refs
    }

    @Test fun shutDownPagesAreCollected() {
        val all = ArrayList<WeakReference<*>>()
        repeat(4) { all += load() }
        assertTrue(gcUntil(all), "a shut-down page was still reachable: ${all.indices.filter { all[it].get() != null }} of ${all.size} objects")
    }

    @Test fun pagesLeftByNavigationAreCollected() {
        val dir = java.nio.file.Files.createTempDirectory("pagerelease").toFile()
        val files = (0..1).map { java.io.File(dir, "p$it.html").also { f -> f.writeText(html) } }
        val tab = Tab(platform, HttpClient())
        tab.javascriptEnabled = true
        val old = ArrayList<WeakReference<*>>()
        try {
            repeat(5) { i ->
                tab.load(files[i % 2].toURI().toString())
                val end = System.currentTimeMillis() + 20_000
                while ((tab.loading || tab.page.tree == null && tab.page.doc.body == null) && System.currentTimeMillis() < end) Thread.sleep(10)
                Thread.sleep(100)
                if (i < 4) { tab.page.ensureLayout(); old += WeakReference(tab.page); old += WeakReference(tab.page.doc) }
            }
            // the last page stays open; the ones before it (all but the final pair of references) must go
            assertTrue(gcUntil(old.dropLast(2)), "pages left by navigation stayed reachable")
        } finally { tab.close(); dir.deleteRecursively() }
    }

    /**
     * Different documents one after another in one tab, as a user browses: each page has a script big enough for the shared compiled-script
     * cache with a tagged template (its template object once kept its page's realm alive through the cached code), a live interval, an
     * observer, a fetch that never gets an answer, and the tab keeps a history entry for each page (entries hold a URL, not a page).
     */
    @Test fun pagesOfDifferentSitesAreCollectedWithTheirTimersObserversAndFetches() {
        val dir = java.nio.file.Files.createTempDirectory("pagerelease2").toFile()
        val silent = java.net.ServerSocket(0)   // accepts and never answers: a pending fetch
        val held = java.util.Collections.synchronizedList(ArrayList<java.net.Socket>())
        val acceptor = Thread { try { while (true) held.add(silent.accept()) } catch (e: Exception) {} }.also { it.isDaemon = true; it.start() }
        fun site(i: Int): java.io.File {
            // over 4096 characters so that CompiledScripts keeps the compiled script (it is shared between pages), unique per site
            val pad = (0 until 200).joinToString("\n") { "function pad${i}_$it(a, b) { return a + b * $it + '$i' }" }
            val f = java.io.File(dir, "s$i.html")
            val js = "function tag(s, v) { return s.raw.join('|') + v }\n" +
                "window.t = tag\u0060a\u0024{1}b\u0060;\n" +   // a tagged template
                "setInterval(function () { window.n = (window.n || 0) + 1 }, 20);\n" +
                "new ResizeObserver(function () { window.r = 1 }).observe(document.getElementById('d'));\n" +
                "new IntersectionObserver(function () { window.i = 1 }).observe(document.getElementById('d'));\n" +
                "document.getElementById('a').addEventListener('click', function () { window.c = 1 });\n" +
                "fetch('http://127.0.0.1:" + silent.localPort + "/slow').then(function () { window.f = 1 }, function () {});\n"
            f.writeText("<!doctype html><title>site " + i + "</title><style>p{color:red}</style><body><p id=a>page " + i + "</p><div id=d style='height:50px'></div><script>" + pad + "\n" + js + "</script>")
            return f
        }
        val files = (0..3).map { site(it) }
        val tab = Tab(platform, HttpClient())
        tab.javascriptEnabled = true
        val old = ArrayList<WeakReference<*>>()
        try {
            fun open(u: String) {
                tab.load(u)
                val end = System.currentTimeMillis() + 20_000
                while ((tab.loading || tab.page.doc.body == null) && System.currentTimeMillis() < end) Thread.sleep(10)
                Thread.sleep(150)
                tab.page.ensureLayout()
            }
            for (round in 0..1) for (f in files) {
                open(f.toURI().toString())
                assertTrue(tab.page.doc.getElementsByTagName("title").first().textContent.startsWith("site"))
                old += WeakReference(tab.page); old += WeakReference(tab.page.doc); old += WeakReference(tab.page.tree)
            }
            tab.back(); Thread.sleep(500)   // back reloads the entry's page: a new Page, the one shown before it goes
            assertTrue(CompiledScripts.hits > 0, "the shared compiled-script cache was not used, so the test does not cover it")
            open(files[0].toURI().toString())
            // every page recorded above has been replaced by now (the open one is a later load)
            assertTrue(gcUntil(old), "a page left by navigation stayed reachable: ${old.indices.filter { old[it].get() != null }} of ${old.size}")
            assertTrue(tab.history.size >= 8)
        } finally { tab.close(); silent.close(); held.forEach { try { it.close() } catch (e: Exception) {} }; dir.deleteRecursively() }
    }
}
