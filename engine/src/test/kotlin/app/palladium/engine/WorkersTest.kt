package app.palladium.engine

import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.*

/** Dedicated Web Workers: a realm without DOM per worker on the page's one script thread (see NOTES-workers.md). */
class WorkersTest {
    private val logs = ArrayList<String>()
    private val platform = object : Platform {
        override val measurer = object : TextMeasurer {
            override fun width(text: String, font: FontSpec): Double = text.length * 8.0
            override fun ascent(font: FontSpec) = 12.0
            override fun descent(font: FontSpec) = 4.0
        }
        override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? = null
        override fun log(msg: String) { synchronized(logs) { logs.add(msg) } }
    }
    private val files = ConcurrentHashMap<String, String>()
    private lateinit var server: HttpServer
    private lateinit var other: HttpServer
    private lateinit var base: String
    private lateinit var cross: String
    private val opened = ArrayList<Page>()

    private fun serve(s: HttpServer) {
        s.executor = java.util.concurrent.Executors.newCachedThreadPool()
        s.createContext("/") { ex ->
            val path = ex.requestURI.path
            val body = files[path]
            if (body == null) { ex.sendResponseHeaders(404, -1); ex.close(); return@createContext }
            val b = body.toByteArray()
            ex.responseHeaders.add("Content-Type", if (path.endsWith(".js") || path.endsWith(".mjs")) "text/javascript" else "text/html")
            ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
        }
        s.start()
    }
    @BeforeTest fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0); serve(server); base = "http://127.0.0.1:${server.address.port}"
        other = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0); serve(other); cross = "http://127.0.0.1:${other.address.port}"
    }
    @AfterTest fun stop() { opened.forEach { it.release() }; server.stop(0); other.stop(0) }

    private fun open(main: String, budgetMs: Long? = null): Page {
        files["/main"] = "<!doctype html><title>t</title><body><script>window.res = []; function log(x) { res.push(typeof x === 'string' ? x : JSON.stringify(x)); }</script><script>$main</script>"
        val p = Page(platform, HttpClient().also { it.cacheEnabled = false })
        p.javascriptEnabled = true; p.deviceWidth = 400.0; p.deviceHeight = 800.0
        if (budgetMs != null) p.scriptBudgetMs = budgetMs
        opened.add(p)
        p.load("$base/main"); p.layout()
        return p
    }
    private fun eval(p: Page, code: String): String {
        val key = "r" + System.nanoTime()
        p.evalHarness("try { var out = ''; $code; document.documentElement.setAttribute('$key', String(out)); } catch (e) { document.documentElement.setAttribute('$key', 'ERR ' + e.name + ': ' + e.message); }")
        return p.doc.documentElement!!.getAttribute(key) ?: "(no answer) " + synchronized(logs) { logs.takeLast(8) }
    }
    /** What the page's `log()` collected, once it has at least [n] entries (or [ms] passed). */
    private fun results(p: Page, n: Int, ms: Long = 8000): List<String> {
        val end = System.currentTimeMillis() + ms
        var last = ""
        while (System.currentTimeMillis() < end) {
            last = eval(p, "out = res.length")
            val len = last.toIntOrNull() ?: 0
            if (len >= n) return (0 until len).map { eval(p, "out = res[$it]") }
            Thread.sleep(40)
        }
        fail("expected $n results, got $last; logs: " + synchronized(logs) { logs.filter { it.contains("worker") || it.contains("js") }.takeLast(12) })
    }

    @Test fun echoWorker() {
        files["/echo.js"] = "onmessage = function (e) { postMessage({ echo: e.data, name: self.name, path: location.pathname, same: self === globalThis, scope: typeof WorkerGlobalScope, doc: typeof document, win: typeof window }); };"
        val p = open("var w = new Worker('/echo.js', { name: 'bob' }); w.onmessage = function (e) { log(e.data); }; w.postMessage({ a: [1, 2, { b: 3 }], d: new Date(5), m: new Map([[1, 2]]) }); w.postMessage('second');")
        val r = results(p, 2)
        assertEquals("""{"echo":{"a":[1,2,{"b":3}],"d":"1970-01-01T00:00:00.005Z","m":{}},"name":"bob","path":"/echo.js","same":true,"scope":"function","doc":"undefined","win":"undefined"}""", r[0])
        assertEquals("""{"echo":"second","name":"bob","path":"/echo.js","same":true,"scope":"function","doc":"undefined","win":"undefined"}""", r[1])
        assertEquals("1", eval(p, "out = String(res.length > 0 && w instanceof Worker && w instanceof EventTarget ? 1 : 0)"))
    }

    @Test fun blobAndDataWorkers() {
        val p = open("""
            var code = "onmessage = function (e) { postMessage('blob:' + e.data + ':' + (location.protocol)); };";
            var u = URL.createObjectURL(new Blob([code], { type: 'text/javascript' }));
            log(u.slice(0, 5));
            var w = new Worker(u); w.onmessage = function (e) { log(e.data); URL.revokeObjectURL(u); }; w.postMessage('x');
            var d = new Worker('data:text/javascript,onmessage%3Dfunction(e)%7Bpostmessage%3D0%3BpostMessage(%22data%3A%22%2Be.data%2B%22%3A%22%2Blocation.protocol)%7D');
            d.onmessage = function (e) { log(e.data); }; d.postMessage('y');
        """.trimIndent())
        val r = results(p, 3)
        assertEquals("blob:", r[0])
        assertTrue(r.contains("blob:x:blob:"), r.toString())
        assertTrue(r.contains("data:y:data:"), r.toString())
    }

    /** The blob is resolved when the Worker is constructed: BBC revokes the URL on the next line (Chrome allows it). */
    @Test fun aWorkerFromAnAlreadyRevokedBlobUrlStillStarts() {
        val p = open("""
            var u = URL.createObjectURL(new Blob(["onmessage = function (e) { postMessage('revoked-ok:' + e.data); };"], { type: 'text/javascript' }));
            var w = new Worker(u); URL.revokeObjectURL(u);
            w.onmessage = function (e) { log(e.data); }; w.onerror = function () { log('error'); };
            w.postMessage('x');
            var m = URL.createObjectURL(new Blob(["export const v = 7; postMessage('module-ok');"], { type: 'text/javascript' }));
            var mw = new Worker(m, { type: 'module' }); URL.revokeObjectURL(m);
            mw.onmessage = function (e) { log(e.data); }; mw.onerror = function () { log('module-error'); };
        """.trimIndent())
        val r = results(p, 2)
        assertTrue(r.contains("revoked-ok:x"), r.toString() + synchronized(logs) { logs.filter { it.contains("worker") } })
        assertTrue(r.contains("module-ok"), r.toString())
        assertTrue(synchronized(logs) { logs.none { it.contains("script failed to load") } }, "worker load failed: " + synchronized(logs) { logs.filter { it.contains("worker") } })
    }

    /** `fetch(blobUrl)` and `importScripts(blobUrl)` read the data at the call too: revoking right after the call changes nothing. */
    @Test fun fetchAndImportScriptsOfABlobUrlResolveAtTheCall() {
        files["/imp.js"] = "onmessage = function () { var u = URL.createObjectURL(new Blob(['self.imported = \\'yes\\''], { type: 'text/javascript' })); importScripts(u); URL.revokeObjectURL(u); postMessage('imported:' + self.imported); };"
        val p = open("""
            var u = URL.createObjectURL(new Blob(['hello blob'], { type: 'text/plain' }));
            fetch(u).then(function (r) { return r.text(); }).then(function (t) { log('fetched:' + t); }, function (e) { log('fetch-failed:' + e.message); });
            var x = new XMLHttpRequest(); x.open('GET', u); x.onload = function () { log('xhr:' + x.responseText); }; x.onerror = function () { log('xhr-failed'); }; x.send();
            URL.revokeObjectURL(u);
            var w = new Worker('/imp.js');
            w.onmessage = function (e) { log(e.data); };
            w.postMessage('go');
        """.trimIndent())
        val r = results(p, 3)
        assertTrue(r.contains("fetched:hello blob"), r.toString())
        assertTrue(r.contains("xhr:hello blob"), r.toString())
        assertTrue(r.contains("imported:yes"), r.toString())
    }

    @Test fun moduleWorkerImportsModules() {
        files["/lib.mjs"] = "export const answer = 40; export function add(a, b) { return a + b; }"
        files["/w.mjs"] = "import { answer, add } from './lib.mjs'; const url = import.meta.url; onmessage = (e) => postMessage({ v: add(answer, e.data), url: url.slice(url.lastIndexOf('/')), classic: typeof importScripts }); const m = await import('./lib.mjs'); postMessage('dyn:' + m.answer);"
        val p = open("var w = new Worker('/w.mjs', { type: 'module' }); w.onmessage = function (e) { log(e.data); }; w.postMessage(2);")
        val r = results(p, 2)
        assertTrue(r.contains("dyn:40"), r.toString())
        assertTrue(r.contains("""{"v":42,"url":"/w.mjs","classic":"function"}"""), r.toString())
    }

    @Test fun importScriptsRunsClassicScriptsInOrder() {
        files["/a.js"] = "var order = ['a'];"
        files["/b.js"] = "order.push('b'); function fromB() { return 'B'; }"
        files["/w.js"] = "importScripts('a.js', '/b.js'); postMessage(order.join() + fromB()); try { importScripts('/missing.js'); } catch (e) { postMessage(e.name); }"
        val p = open("var w = new Worker('/w.js'); w.onmessage = function (e) { log(e.data); };")
        assertEquals(listOf("a,bB", "NetworkError"), results(p, 2))
    }

    @Test fun uncaughtErrorFiresErrorEventOnTheWorkerObject() {
        files["/bad.js"] = "postMessage('up');\nfunction f() { throw new Error('boom'); }\nonmessage = function () { f(); };"
        val p = open("var w = new Worker('/bad.js'); w.onmessage = function () { w.postMessage(1); }; w.onerror = function (e) { log([e instanceof ErrorEvent, e.message, e.filename.slice(-7), e.lineno].join('|')); e.preventDefault(); };")
        assertEquals("true|Uncaught Error: boom|/bad.js|2", results(p, 1)[0])
    }

    @Test fun scriptThatFailsToLoadFiresError() {
        val p = open("var w = new Worker('/nothing.js'); w.onerror = function (e) { log('error:' + (e instanceof ErrorEvent)); };")
        assertEquals("error:false", results(p, 1)[0])
    }

    @Test fun crossOriginScriptIsRefused() {
        val p = open("1")
        assertEquals("SecurityError", eval(p, "try { new Worker('$cross/x.js'); } catch (e) { out = e.name }"))
    }

    @Test fun terminateStopsTimersAndMessages() {
        files["/t.js"] = "var n = 0; setInterval(function () { postMessage(++n); }, 10);"
        val p = open("var w = new Worker('/t.js'); var got = 0; w.onmessage = function (e) { got++; if (got === 3) { w.terminate(); log('terminated at ' + got); } };")
        assertEquals("terminated at 3", results(p, 1)[0])
        Thread.sleep(200)
        assertEquals("3", eval(p, "out = got"))
        assertEquals(0, p.workerCountForTest())
    }

    @Test fun timersInsideAWorker() {
        files["/timers.js"] = """
            var out = [];
            setTimeout(function () { out.push('t30'); }, 30);
            setTimeout(function (a, b) { out.push('t0:' + a + b); }, 0, 'x', 'y');
            var c = setTimeout(function () { out.push('cleared'); }, 5); clearTimeout(c);
            var i = 0; var h = setInterval(function () { out.push('i' + (++i)); if (i === 3) clearInterval(h); }, 5);
            Promise.resolve().then(function () { out.push('micro'); }); queueMicrotask(function () { out.push('qm'); });
            setTimeout(function () { postMessage(out.join()); }, 120);
        """.trimIndent()
        val p = open("var w = new Worker('/timers.js'); w.onmessage = function (e) { log(e.data); };")
        assertEquals("micro,qm,t0:xy,i1,i2,i3,t30", results(p, 1)[0].let { it })
    }

    @Test fun transferredArrayBuffersMoveAndDetach() {
        files["/buf.js"] = "onmessage = function (e) { var b = e.data; var v = new Uint8Array(b); v[0] = 99; postMessage({ len: b.byteLength, first: v[0] }); var back = new Uint8Array([7, 8, 9]).buffer; postMessage(back, [back]); postMessage('after:' + back.byteLength); };"
        val p = open("var w = new Worker('/buf.js'); var ab = new Uint8Array([1, 2, 3, 4]).buffer; w.onmessage = function (e) { log(e.data instanceof ArrayBuffer ? 'buf:' + new Uint8Array(e.data).join('-') : e.data); }; w.postMessage(ab, [ab]); log('sent:' + ab.byteLength);")
        val r = results(p, 4)
        assertEquals("sent:0", r[0])
        assertTrue(r.contains("""{"len":4,"first":99}"""), r.toString())
        assertTrue(r.contains("buf:7-8-9"), r.toString())
        assertTrue(r.contains("after:0"), r.toString())
    }

    @Test fun messagePortsCanBeTransferredBothWays() {
        files["/ports.js"] = """
            onmessage = function (e) {
              var port = e.ports[0];
              port.onmessage = function (m) { port.postMessage('port got ' + m.data); };
              var own = new MessageChannel(); own.port2.onmessage = function (m) { postMessage('inner ' + m.data); }; own.port1.postMessage('hi');
              var back = new MessageChannel(); back.port1.onmessage = function (m) { postMessage('back ' + m.data); };
              postMessage('here', [back.port2]);
            };
        """.trimIndent()
        val p = open("""
            var w = new Worker('/ports.js'); var ch = new MessageChannel();
            ch.port1.onmessage = function (e) { log(e.data); };
            w.onmessage = function (e) { if (e.ports.length) e.ports[0].postMessage('ping'); else log(e.data); };
            w.postMessage('go', [ch.port2]); ch.port1.postMessage('first');
        """.trimIndent())
        val r = results(p, 3)
        assertTrue(r.contains("port got first"), r.toString())
        assertTrue(r.contains("inner hi"), r.toString())
        assertTrue(r.contains("back ping"), r.toString())
    }

    @Test fun workerHasFetchCryptoEncodingAndTheWindowsNavigator() {
        files["/data.txt"] = "from the server"
        files["/api.js"] = """
            fetch('/data.txt').then(function (r) { return r.text(); }).then(function (t) { postMessage('fetch:' + t); });
            var x = new XMLHttpRequest(); x.open('GET', '/data.txt'); x.onload = function () { postMessage('xhr:' + x.responseText); }; x.send();
            var a = new Uint8Array(4); crypto.getRandomValues(a);
            postMessage('misc:' + [a.length, new TextEncoder().encode('é').length, new TextDecoder().decode(new Uint8Array([104, 105])), atob(btoa('ok')), typeof structuredClone, typeof performance.now(), new URL('../x', 'http://h/a/b/c').href, navigator.userAgent === NAV_UA, performance.now() >= 0, typeof OffscreenCanvas, typeof localStorage].join());
            crypto.subtle.digest('SHA-256', new TextEncoder().encode('abc')).then(function (d) { postMessage('sha:' + new Uint8Array(d)[0]); });
            new Blob(['blobtext']).text().then(function (t) { postMessage('blob:' + t); });
        """.trimIndent().replace("NAV_UA", "'__UA__'")
        val p = open("var w = new Worker('/api.js'); w.onmessage = function (e) { log(e.data); };")
        // the window's user agent must be what the worker sees
        val ua = eval(p, "out = navigator.userAgent")
        files["/api.js"] = files["/api.js"]!!.replace("__UA__", ua.replace("\\", "\\\\").replace("'", "\\'"))
        val p2 = open("var w = new Worker('/api.js'); w.onmessage = function (e) { log(e.data); };")
        val r = results(p2, 5)
        assertTrue(r.contains("fetch:from the server"), r.toString())
        assertTrue(r.contains("xhr:from the server"), r.toString())
        assertTrue(r.contains("sha:186"), r.toString())
        assertTrue(r.contains("blob:blobtext"), r.toString())
        assertTrue(r.contains("misc:4,2,hi,ok,function,number,http://h/a/x,true,true,undefined,undefined"), r.toString())
    }

    @Test fun nineWorkersAreTooMany() {
        files["/idle.js"] = "onmessage = function () {};"
        val p = open("var ws = []; for (var i = 0; i < 9; i++) { var w = new Worker('/idle.js'); (function (n) { w.onerror = function () { log('error ' + n); }; })(i); ws.push(w); }")
        assertEquals("error 8", results(p, 1)[0])
        assertEquals(8, p.workerCountForTest())
        eval(p, "ws[0].terminate(); out = 1")
        assertEquals(7, p.workerCountForTest())
    }

    @Test fun aBusyWorkerDoesNotFreezeThePageAndIsStopped() {
        files["/busy.js"] = "onmessage = function () { while (true) {} };"
        val p = open("var w = new Worker('/busy.js'); w.postMessage(1); var t0 = Date.now(); var ticks = 0; var h = setInterval(function () { ticks++; }, 20);", budgetMs = 600)
        val t0 = System.currentTimeMillis()
        for (i in 0 until 12) { w(p); Thread.sleep(20) }
        // the worker lets the page's tasks in every few tens of ms, so these page tasks did not wait for its loop, and the page's timer kept running
        assertTrue(System.currentTimeMillis() - t0 < 3_000, "page tasks waited for the busy worker: ${System.currentTimeMillis() - t0} ms")
        val end = System.currentTimeMillis() + 9000
        while (System.currentTimeMillis() < end && synchronized(logs) { logs.none { it.contains("ran too long") && it.contains("workers: #") } }) Thread.sleep(50)
        assertTrue(synchronized(logs) { logs.any { it.contains("workers: #") && it.contains("ran too long") } }, synchronized(logs) { logs.filter { it.contains("worker") }.toString() })
        assertTrue(eval(p, "out = ticks").toInt() > 0)
    }
    private fun Page.workerCountForTest() = topPage.workerCount.get()
    private fun w(p: Page) { eval(p, "out = 1") }

    @Test fun workersStopWhenThePageIsLeft() {
        files["/loop.js"] = "setInterval(function () { postMessage(1); }, 5);"
        val p = open("var w = new Worker('/loop.js'); var got = 0; w.onmessage = function () { got++; };")
        results(p, 0)
        val end = System.currentTimeMillis() + 3000
        while (System.currentTimeMillis() < end && eval(p, "out = got").toInt() < 2) Thread.sleep(20)
        assertEquals(1, p.workerCountForTest())
        p.retire()
        assertEquals(0, p.workerCountForTest())
        assertTrue(synchronized(logs) { logs.any { it.startsWith("workers: #1 stopped (navigating away)") } }, synchronized(logs) { logs.filter { it.contains("worker") }.toString() })
    }

    @Test fun framesWorkersAreSeparateAndStopWithTheFrame() {
        files["/frame"] = "<!doctype html><body><script>var w = new Worker('/idle.js'); w.onmessage = function (e) { parent.res.push('frame worker ' + e.data); }; w.postMessage('hi');</script>"
        files["/idle.js"] = "onmessage = function (e) { postMessage(e.data + '!'); };"
        val p = open("var f = document.createElement('iframe'); f.src = '/frame'; document.body.appendChild(f);")
        assertEquals("frame worker hi!", results(p, 1)[0])
        assertEquals(1, p.workerCountForTest())
    }

    @Test fun theScopeHasNoWindowAndTheNamesOfAWorker() {
        files["/probe.js"] = "var ks = Object.getOwnPropertyNames(self); postMessage(JSON.stringify({ has: ks.filter(function (k) { return /^(document|window|Node|Element|HTMLElement|localStorage|sessionStorage|alert|screen|history|innerWidth|getComputedStyle|requestAnimationFrame|matchMedia|customElements|MutationObserver)\\$/.test(k); }), need: ['fetch', 'setTimeout', 'postMessage', 'importScripts', 'close', 'self', 'location', 'navigator', 'URL', 'Blob', 'crypto', 'performance', 'MessageChannel', 'structuredClone'].filter(function (k) { return !(k in self); }) }));"
        val p = open("var w = new Worker('/probe.js'); w.onmessage = function (e) { log(e.data); };")
        assertEquals("""{"has":[],"need":[]}""", results(p, 1)[0])
    }

    @Test fun eachSideResolvesGlobalsInItsOwnRealm() {
        // the same global names on both sides; callbacks run from the other side's task (the page's onmessage from the worker's postMessage)
        files["/own.js"] = "var shared = 'worker'; function who() { return shared + ':' + typeof document; } onmessage = function (e) { postMessage(who() + ':' + e.data); };"
        val p = open("var shared = 'page'; function who() { return shared + ':' + typeof document; } var w = new Worker('/own.js'); w.onmessage = function (e) { log(who() + '|' + e.data); }; w.postMessage('hi');")
        assertEquals("page:object|worker:undefined:hi", results(p, 1)[0])
    }

    @Test fun aLongWorkerComputationIsSlicedSoThePageKeepsRunningAndTheWorkerIsNotStopped() {
        // about 1.5 s of work, more than the page's budget below: it is the worker's own budget (6x) that counts, and only the time it runs itself
        files["/long.js"] = "onmessage = function () { var t = Date.now(), n = 0; while (Date.now() - t < 1500) { n++; } postMessage('done'); };"
        val p = open("window.ticks = 0; window.gaps = 0; window.last = Date.now(); setInterval(function () { var now = Date.now(); if (now - last > 400) gaps++; last = now; ticks++; }, 20); var w = new Worker('/long.js'); w.onmessage = function (e) { log(e.data + ':' + ticks + ':' + gaps); }; setTimeout(function () { w.postMessage(1); }, 100);", budgetMs = 1000)
        val r = results(p, 1, 20_000)[0].split(':')
        assertEquals("done", r[0])
        assertTrue(r[1].toInt() >= 10, "the page's timer ran ${r[1]} times while the worker computed")
        assertEquals("0", r[2], "no gap of 400 ms or more between the page's timer ticks")
        assertTrue(synchronized(logs) { logs.none { it.contains("workers: #") && it.contains("ran too long") } })
    }
}
