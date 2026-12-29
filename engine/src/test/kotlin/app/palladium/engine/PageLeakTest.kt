package app.palladium.engine

import app.palladium.engine.browser.Tab
import app.palladium.engine.js.Realm
import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.net.Response
import app.palladium.engine.page.*
import org.junit.jupiter.api.Timeout
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.*

/**
 * After visiting several heavy pages in one tab (iframes of two origins with their own frames and workers, workers made from revoked blob
 * URLs, message ports handed between realms, closures of one window stored in another, timers, hung fetches), every earlier Page, its
 * document and render tree, every FrameContext and frame Page, and every Realm (windows, frames, workers) must be garbage once the tab
 * has moved on. A process-wide object that remembers anything of a realm (`NoLayout.events` did, for every worker) fails this.
 */
@Timeout(240)
class PageLeakTest {
    private val platform = object : Platform {
        override val measurer = object : TextMeasurer {
            override fun width(text: String, font: FontSpec): Double = text.length * 8.0
            override fun ascent(font: FontSpec) = 12.0
            override fun descent(font: FontSpec) = 4.0
        }
        override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? = null
    }
    private val files = ConcurrentHashMap<String, String>()
    @Volatile private var hung = 0

    private fun gcUntil(refs: List<Pair<String, WeakReference<*>>>): List<String> {
        repeat(40) { System.gc(); if (refs.all { it.second.get() == null }) return emptyList(); Thread.sleep(50) }
        return refs.filter { it.second.get() != null }.map { it.first }
    }

    @Test fun aPendingMetaRefreshDoesNotRetainThePreviousPage() {
        val tab = Tab(platform, HttpClient())
        try {
            tab.load("about:refresh", localHtml = {
                """<!doctype html><meta http-equiv="refresh" content="3600;url=about:target"><title>refresh</title><p>old"""
            })
            awaitPage(tab, "refresh")
            val old = WeakReference(tab.page)
            tab.load("about:replacement", localHtml = { "<!doctype html><title>replacement</title><p>new" })
            awaitPage(tab, "replacement")
            assertEquals(emptyList(), gcUntil(listOf("pending refresh page" to old)))
        } finally { tab.close() }
    }

    private fun awaitPage(tab: Tab, title: String) {
        val end = System.nanoTime() + 10_000_000_000L
        while ((tab.loading || tab.title != title) && System.nanoTime() < end) Thread.sleep(10)
        assertFalse(tab.loading)
        assertEquals(title, tab.title)
    }

    private fun site(i: Int) {
        val pad = "x".repeat(20000)
        files["https://h$i.test/"] = """<!doctype html><title>heavy $i</title><style>p{color:red}</style><body><p id=a>page $i $pad</p>
            <iframe id=f1 src="/frame.html?$i" width=200 height=100></iframe>
            <iframe id=f2 src="https://ads$i.test/ad.html" width=200 height=100></iframe>
            <script>
              // a worker from a URL and one from a blob URL that is revoked at once
              window.w1 = new Worker('/w.js');
              w1.onmessage = function (e) { window.got1 = e.data };
              var b = new Blob(['onmessage = function (e) { postMessage("blob:" + e.data); };'], { type: 'text/javascript' });
              var u = URL.createObjectURL(b); window.w2 = new Worker(u); URL.revokeObjectURL(u);
              w2.onmessage = function (e) { window.got2 = e.data };
              // a port handed to a worker, one kept by the page
              var mc = new MessageChannel(); window.mcPort = mc.port1; mc.port1.onmessage = function (e) { window.gotPort = e.data };
              w1.postMessage('hello', [mc.port2]);
              w2.postMessage('hi');
              for (var k = 0; k < 200; k++) setTimeout(function () { window.tick = 1 }, 20000 + k);
              setInterval(function () { window.n = (window.n || 0) + 1 }, 40);
              (function raf() { requestAnimationFrame(raf) })();
              fetch('/never').then(function () {}, function () {});
              new MutationObserver(function () {}).observe(document.body, { childList: true, subtree: true });
              window.addEventListener('message', function (e) { window.lastMsg = e.data });
              window.fromFrame = null;
              window.pageFn = function (x) { window.pf = x; setTimeout(function () { window.pf2 = 1 }, 90000); };   // a frame calls this: its timer is queued in this realm from the frame's task
              // frames made and removed by script: srcdoc, a document.write'n blank one, one navigated twice
              var dyn = document.createElement('iframe'); dyn.srcdoc = '<p>dyn</p><script>parent.dynCb = function () { return 1 }; setInterval(function () {}, 30)<\/script>'; document.body.appendChild(dyn);
              var blank = document.createElement('iframe'); document.body.appendChild(blank);
              blank.contentWindow.document.write('<p>blank</p><script>parent.blankCb = function () { return 2 }<\/script>'); blank.contentWindow.document.close();
              var nav = document.createElement('iframe'); nav.src = '/inner.html'; document.body.appendChild(nav);
              setTimeout(function () { nav.src = '/frame2.html'; }, 150);
              setTimeout(function () { dyn.remove(); blank.remove(); }, 300);
              document.getElementById('f1').addEventListener('load', function () {
                var cw = this.contentWindow;
                window.frameFn = cw.registered;                 // a closure of the frame's realm, held by the page
                cw.parentCb = function () { return 'parent' };   // a closure of the page's realm, held by the frame
                cw.postMessage({ a: 1, b: [1, 2, 3] }, '*');
              });
            </script>"""
        files["https://h$i.test/frame.html"] = """<!doctype html><title>frame</title><body><div id=fx>frame</div><iframe src="/inner.html" width=50 height=50></iframe>
            <script>
              window.registered = function () { return document.title };
              window.parent.__frameRef = window;                // the page holds the frame's window
              window.parent.frameCb = function () { return window.name };
              var wk = new Worker(URL.createObjectURL(new Blob(['postMessage(1)'], { type: 'text/javascript' })));
              wk.onmessage = function () { window.parent.postMessage('from-frame', '*') };
              setInterval(function () { window.t = (window.t || 0) + 1 }, 30);
              setTimeout(function () { if (window.parent.pageFn) window.parent.pageFn({ k: 1 }); }, 80);
              window.addEventListener('message', function (e) { window.parent.lastFromParent = e.data });
            </script>"""
        files["https://h$i.test/frame2.html"] = "<!doctype html><title>f2</title><body><script>setInterval(function () { window.z = 1 }, 20); window.parent.frame2Cb = function () { return 3 }</script>"
        files["https://h$i.test/inner.html"] = "<!doctype html><title>inner</title><body><p>inner</p><script>setInterval(function(){ window.x = 1 }, 50); window.top.innerCb = function () { return 1 };</script>"
        files["https://ads$i.test/ad.html"] = """<!doctype html><title>ad</title><body><p>ad</p><iframe src="https://ads$i.test/ad2.html" width=30 height=30></iframe>
            <script>
              var u = URL.createObjectURL(new Blob(['onmessage = function (e) { postMessage(e.data) }'], { type: 'text/javascript' }));
              var w = new Worker(u); URL.revokeObjectURL(u); w.postMessage('x');
              var mc = new MessageChannel(); mc.port1.onmessage = function () {}; w.postMessage('p', [mc.port2]);
              window.parent.postMessage({ ready: true, port: 1 }, '*');
              setInterval(function () { window.q = 1 }, 25);
            </script>"""
        files["https://ads$i.test/ad2.html"] = "<!doctype html><title>ad2</title><body><script>setTimeout(function () {}, 500000); window.parent.postMessage('deep', '*')</script>"
        files["https://h$i.test/w.js"] = "onmessage = function (e) { postMessage('w:' + e.data); if (e.ports && e.ports[0]) e.ports[0].postMessage('via-port'); }; setInterval(function () {}, 60);"
    }

    private fun evalText(p: Page, expr: String): String {
        val key = "r" + System.nanoTime()
        p.evalHarness("try { document.documentElement.setAttribute('$key', $expr) } catch (e) { document.documentElement.setAttribute('$key', 'ERR ' + e) }")
        return p.doc.documentElement!!.getAttribute(key) ?: "(no answer)"
    }
    private fun realmOf(p: Page): Realm? = p.scriptRunner()?.currentRealm()

    /** Weak references to everything of [p]'s window tree that must go: the page, its document and tree, frames and their pages and realms, workers' realms. */
    private fun collect(p: Page, tag: String, out: ArrayList<Pair<String, WeakReference<*>>>) {
        out += "$tag Page" to WeakReference(p)
        out += "$tag Document" to WeakReference(p.doc)
        p.tree?.let { out += "$tag RenderTree" to WeakReference(it) }
        realmOf(p)?.let { out += "$tag Realm" to WeakReference(it) }
        val runner = p.scriptRunner()
        if (runner != null) {
            val ws = runner.workers
            val f = ws.javaClass.getDeclaredField("workers"); f.isAccessible = true
            for ((id, w) in (f.get(ws) as Map<*, *>)) {
                out += "$tag WorkerRunner#$id" to WeakReference(w)
                val rf = w!!.javaClass.getDeclaredField("r"); rf.isAccessible = true
                (rf.get(w) as? Realm)?.let { out += "$tag Worker#$id Realm" to WeakReference(it) }
            }
        }
        for (c in p.frames.allContexts()) {
            out += "$tag FrameContext" to WeakReference(c)
            c.page?.let { fp -> out += "$tag frame Page" to WeakReference(fp); out += "$tag frame Document" to WeakReference(fp.doc); realmOf(fp)?.let { out += "$tag frame Realm" to WeakReference(it) }
                fp.scriptRunner()?.let { r -> val ws = r.workers; val f = ws.javaClass.getDeclaredField("workers"); f.isAccessible = true
                    for ((id, w) in (f.get(ws) as Map<*, *>)) { val rf = w!!.javaClass.getDeclaredField("r"); rf.isAccessible = true; (rf.get(w) as? Realm)?.let { out += "$tag frame Worker#$id Realm" to WeakReference(it) } } } }
        }
    }

    @Test fun visitingHeavyPagesLeavesNothingBehind() {
        val n = 3
        for (i in 0 until n) site(i)
        files["https://plain.test/"] = "<!doctype html><title>plain</title><body><p>plain</p>"
        val http = HttpClient()
        http.replay = { req ->
            if (req.url.endsWith("/never")) { hung++; try { Thread.sleep(600_000) } catch (e: InterruptedException) { throw java.io.InterruptedIOException("cancelled") }; null }
            else files[req.url.substringBefore('?')]?.let { Response(req.url, 200, mapOf("content-type" to listOf(if (req.url.substringBefore('?').endsWith(".js")) "text/javascript" else "text/html")), it.toByteArray()) }
                ?: throw java.io.IOException("404 ${req.url}")
        }
        val tab = Tab(platform, http)
        tab.javascriptEnabled = true
        val old = ArrayList<Pair<String, WeakReference<*>>>()
        fun settle() { val end = System.currentTimeMillis() + 30_000; while ((tab.loading || tab.page.doc.body == null) && System.currentTimeMillis() < end) Thread.sleep(10) }
        try {
            for (round in 0..1) for (i in 0 until n) {
                tab.load("https://h$i.test/")
                settle()
                // let the frames load, the workers start and answer
                val end = System.currentTimeMillis() + 20_000
                fun answered() = tab.page.frames.allContexts().size >= 4 && evalText(tab.page, "String(window.got1) + '/' + String(window.got2) + '/' + String(window.gotPort)") == "w:hello/blob:hi/via-port"
                while (!answered() && System.currentTimeMillis() < end) Thread.sleep(50)
                assertTrue(answered(), "the page's workers did not answer (got1/got2/gotPort): " + evalText(tab.page, "String(window.got1) + '/' + String(window.got2) + '/' + String(window.gotPort)"))
                Thread.sleep(300)
                tab.page.ensureLayout()
                collect(tab.page, "h$i.$round", old)
            }
            assertTrue(hung > 0, "the hung fetch was never requested")
            assertTrue(old.count { it.first.contains("FrameContext") } >= 4 * 2 * n / 2, "frames were not collected for the test: ${old.map { it.first }}")
            assertTrue(old.count { it.first.contains("Worker#") && it.first.endsWith("Realm") } >= n, "no worker realms to check: ${old.map { it.first }}")
            tab.load("https://plain.test/")
            settle(); Thread.sleep(300)
            val left = gcUntil(old)
            assertTrue(left.isEmpty(), "still reachable after navigating away (${left.size} of ${old.size}): $left")
        } finally { tab.close() }
    }
}
