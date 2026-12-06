package app.palladium.engine

import app.palladium.engine.browser.Tab
import app.palladium.engine.css.MatchContext
import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.net.Response
import app.palladium.engine.page.*
import org.junit.jupiter.api.Timeout
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.*

/**
 * Modern pages (ES modules with static, dynamic and a never-answered import, custom elements, shadow roots with adoptedStyleSheets,
 * templates, hundreds of timers) must be garbage once the tab has navigated away. The process-wide statics (`MatchContext.NONE`, the
 * compiled-code cache, ...) must not keep a closed page's shadow roots, realm or modules alive (NYT/MDN left 250 MB behind).
 */
@Timeout(180)
class PageReleaseModulesTest {
    private val platform = object : Platform {
        override val measurer = object : TextMeasurer {
            override fun width(text: String, font: FontSpec): Double = text.length * 8.0
            override fun ascent(font: FontSpec) = 12.0
            override fun descent(font: FontSpec) = 4.0
        }
        override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? = null
    }
    private val files = ConcurrentHashMap<String, String>()
    @Volatile private var hungReached = 0

    private fun gcUntil(refs: List<WeakReference<*>>): Boolean {
        repeat(30) { System.gc(); if (refs.all { it.get() == null }) return true; Thread.sleep(50) }
        return false
    }

    private fun site(i: Int) {
        val pad = (0 until 200).joinToString("\n") { "export function pad${i}_$it(a, b) { return a + b * $it + '$i' }" }   // big enough for the shared compiled-code cache
        files["https://s$i.test/"] = """<!doctype html><title>site $i</title><style>p{color:red}</style><body><p id=a>page $i</p><div id=host></div><template id=t><span class=x>templated $i</span></template>
            <my-card-$i></my-card-$i><script type=module src="/main.js"></script>"""
        files["https://s$i.test/main.js"] = """
            import { dep } from './dep.js';
            import './pad.js';
            class Card extends HTMLElement {
              constructor() { super(); const r = this.attachShadow({ mode: 'open' });
                const sh = new CSSStyleSheet(); sh.replaceSync(':host { display:block; color: green } .in { color: blue }');
                r.adoptedStyleSheets = [sh];
                r.innerHTML = '<style>b { color: red }</style><div class=in><b>shadow</b><slot></slot></div>'; }
              connectedCallback() { window.connected = (window.connected || 0) + 1 }
            }
            customElements.define('my-card-$i', Card);
            const host = document.getElementById('host'); const sr = host.attachShadow({ mode: 'open' });
            sr.innerHTML = '<p class=q>inside</p>'; sr.appendChild(document.getElementById('t').content.cloneNode(true));
            for (let k = 0; k < 300; k++) setTimeout(() => { window.tick = k }, 5000 + k);
            setInterval(() => { window.n = (window.n || 0) + 1 }, 30);
            document.body.setAttribute('data-dep', dep);
            import('./lazy.js').then(m => { window.lazy = m.lazy });
            import('./never.js').then(() => { window.never = 1 }, () => {});
        """
        files["https://s$i.test/dep.js"] = "export const dep = 'dep$i';"
        files["https://s$i.test/lazy.js"] = "export const lazy = 'lazy$i';"
        files["https://s$i.test/pad.js"] = pad
    }

    @Test fun modernPagesAreCollectedAfterNavigation() {
        val n = 4
        for (i in 0 until n) site(i)
        val http = HttpClient()
        http.replay = { req ->
            if (req.url.endsWith("/never.js")) { hungReached++; try { Thread.sleep(600_000) } catch (e: InterruptedException) { throw java.io.InterruptedIOException("cancelled") }; null }
            else files[req.url]?.let { Response(req.url, 200, mapOf("content-type" to listOf(if (req.url.endsWith(".js")) "text/javascript" else "text/html")), it.toByteArray()) }
                ?: throw java.io.IOException("404 ${req.url}")
        }
        val tab = Tab(platform, http)
        tab.javascriptEnabled = true
        val old = ArrayList<WeakReference<*>>()
        try {
            for (round in 0..1) for (i in 0 until n) {
                tab.load("https://s$i.test/")
                val end = System.currentTimeMillis() + 30_000
                while ((tab.loading || tab.page.doc.body == null) && System.currentTimeMillis() < end) Thread.sleep(10)
                Thread.sleep(300)
                tab.page.ensureLayout()
                val p = tab.page
                assertEquals("site $i", p.doc.getElementsByTagName("title").first().textContent)
                assertEquals("dep$i", p.doc.body!!.getAttribute("data-dep"), "the module did not run")
                old += WeakReference(p); old += WeakReference(p.doc); old += WeakReference(p.tree)
                p.doc.getElementById("host")?.let { h -> h.shadow?.let { old += WeakReference(it) } }
            }
            assertTrue(hungReached > 0, "the never-answered import was not requested")
            tab.load("https://s0.test/")
            val end = System.currentTimeMillis() + 30_000
            while ((tab.loading || tab.page.doc.body == null) && System.currentTimeMillis() < end) Thread.sleep(10)
            Thread.sleep(300)
            assertTrue(old.size >= 8 * 3)
            assertNull(MatchContextProbe.cachedRoots(), "MatchContext.NONE caches shadow roots")
            assertTrue(gcUntil(old), "a page left by navigation stayed reachable: ${old.indices.filter { old[it].get() != null }} of ${old.size}")
        } finally { tab.close() }
    }

    /** A load cancelled while its module graph is half fetched (a static dependency never answers) must not keep the page either. */
    @Test fun loadsCancelledWhileModulesAreInFlightAreCollected() {
        for (i in 0 until 2) site(i)
        files["https://slow.test/"] = "<!doctype html><title>slow</title><body><div id=h></div><my-x></my-x><script type=module src=/main.js></script>"
        files["https://slow.test/main.js"] = "import './a.js'; import './never.js'; document.body.setAttribute('data-ran', '1');"
        files["https://slow.test/a.js"] = "customElements.define('my-x', class extends HTMLElement { constructor() { super(); this.attachShadow({mode:'open'}).innerHTML = '<p>x</p>' } }); setTimeout(() => {}, 100000); export const a = 1;"
        val http = HttpClient()
        http.replay = { req ->
            if (req.url.endsWith("/never.js")) { hungReached++; try { Thread.sleep(600_000) } catch (e: InterruptedException) { throw java.io.InterruptedIOException("cancelled") }; null }
            else files[req.url]?.let { Response(req.url, 200, mapOf("content-type" to listOf(if (req.url.endsWith(".js")) "text/javascript" else "text/html")), it.toByteArray()) } ?: throw java.io.IOException("404 ${req.url}")
        }
        val tab = Tab(platform, http)
        tab.javascriptEnabled = true
        val old = ArrayList<WeakReference<*>>()
        try {
            repeat(3) {
                val before = hungReached
                tab.load("https://slow.test/")
                val end = System.currentTimeMillis() + 30_000
                while (hungReached == before && System.currentTimeMillis() < end) Thread.sleep(10)
                assertTrue(hungReached > before, "the module graph never reached the hung import")
                Thread.sleep(200)
                tab.page.let { old += WeakReference(it); old += WeakReference(it.doc) }
                tab.load("https://s0.test/")   // cancels the load
                val end2 = System.currentTimeMillis() + 30_000
                while ((tab.loading || tab.page.doc.body == null) && System.currentTimeMillis() < end2) Thread.sleep(10)
            }
            Thread.sleep(300)
            assertTrue(gcUntil(old), "a cancelled load stayed reachable: ${old.indices.filter { old[it].get() != null }} of ${old.size}")
        } finally { tab.close() }
    }
}

/** Reads the shared [MatchContext.NONE]'s per-root cache by reflection: it must stay empty. */
private object MatchContextProbe {
    fun cachedRoots(): String? {
        val f = MatchContext::class.java.getDeclaredField("scoped"); f.isAccessible = true
        val m = f.get(MatchContext.NONE) as Map<*, *>?
        return if (m.isNullOrEmpty()) null else "${m.size} roots"
    }
}
