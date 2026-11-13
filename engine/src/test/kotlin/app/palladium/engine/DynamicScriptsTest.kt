package app.palladium.engine

import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Timeout
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

/** Scripts inserted by scripts (createElement('script') + appendChild...), document.write and defer, against a local server. */
@Timeout(60)
class DynamicScriptsTest {
    private val logs = java.util.Collections.synchronizedList(ArrayList<String>())
    private val platform = object : Platform {
        override val measurer = object : TextMeasurer {
            override fun width(text: String, font: FontSpec): Double = text.length * 8.0
            override fun ascent(font: FontSpec) = 12.0
            override fun descent(font: FontSpec) = 4.0
        }
        override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? = null
        override fun log(msg: String) { logs.add(msg) }
    }
    private val servers = ArrayList<HttpServer>()
    private val pages = ArrayList<Page>()
    @AfterTest fun stop() { pages.forEach { it.shutdown() }; servers.forEach { it.stop(0) } }
    private val requests = AtomicInteger()

    /** Serves /<name>.js as `log.push('<name>')` after `?ms` (the query) of delay; /hang waits 10 s; /404 is missing. */
    private fun server(extra: (HttpExchange) -> String? = { null }): String {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.executor = java.util.concurrent.Executors.newCachedThreadPool()
        s.createContext("/") { ex ->
            try {
                requests.incrementAndGet()
                val path = ex.requestURI.path
                ex.requestURI.query?.toLongOrNull()?.let { Thread.sleep(it) }
                if (path == "/hang") Thread.sleep(10_000)
                val body = extra(ex) ?: if (path.endsWith(".js") && path != "/404.js") "log.push('${path.removePrefix("/").removeSuffix(".js")}')" else null
                if (body == null) ex.sendResponseHeaders(404, -1)
                else { val b = body.toByteArray(); ex.responseHeaders.add("Content-Type", "text/javascript"); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.write(b) }
            } catch (e: Exception) {} finally { ex.close() }
        }
        s.start(); servers.add(s)
        return "http://127.0.0.1:${s.address.port}"
    }

    private fun page(base: String, body: String, live: Boolean = false, setup: (Page) -> Unit = {}): Page =
        Page(platform, HttpClient().also { it.cacheEnabled = false }).also { p ->
            pages.add(p); p.javascriptEnabled = true; p.liveScripts = live; setup(p)
            p.loadHtml("<head><title></title></head><body><script>var log = [];</script>$body</body>", "$base/index.html")
        }
    private fun title(p: Page) = p.doc.getElementsByTagName("title").firstOrNull()?.textContent ?: ""
    private fun load(src: String, extra: String = "") = "(function(){ var s = document.createElement('script'); s.src = '$src'; $extra document.head.appendChild(s) })();"
    private fun waitFor(p: Page, ms: Long = 5000, cond: () -> Boolean) { val end = System.currentTimeMillis() + ms; while (!cond() && System.currentTimeMillis() < end) Thread.sleep(10) }

    @Test fun inlineScriptsRunAtInsertionOnceWithCurrentScript() {
        val p = page(server(), "<script id=outer>var s = document.createElement('script'); s.id = 'dyn';" +
            "s.text = 'log.push(\"ran:\" + document.currentScript.id)'; log.push('before'); document.body.appendChild(s); log.push('after');" +
            "document.head.appendChild(s);" +   // moving it does not run it again
            "var t = document.createElement('script'); document.body.appendChild(t); t.appendChild(document.createTextNode('log.push(\"late text\")'));" +
            "document.title = log.join(',') + ':' + document.currentScript.id</script>")
        assertEquals("before,ran:dyn,after,late text:outer", title(p))
    }

    @Test fun markupScriptsDoNotRunButBuiltOnesInsideFragmentsDo() {
        val p = page(server(), "<div id=d></div><script>var d = document.getElementById('d');" +
            "d.innerHTML = '<script>log.push(\"innerHTML\")<\\/script>'; d.insertAdjacentHTML('beforeend', '<script>log.push(\"adjacent\")<\\/script>');" +
            "var f = document.createDocumentFragment(), s = document.createElement('script'); s.text = 'log.push(\"fragment\")'; f.appendChild(s);" +
            "var w = document.createElement('div'); var s2 = document.createElement('script'); s2.text = 'log.push(\"nested\")'; w.appendChild(s2);" +
            "log.push('detached'); d.appendChild(f); d.appendChild(w); d.appendChild(d.firstChild.cloneNode(true));" +
            "document.title = log.join(',')</script>")
        assertEquals("detached,fragment,nested", title(p))
    }

    @Test fun externalScriptsRunBeforeLoadWithLoadAndErrorEvents() {
        val base = server()
        val p = page(base, "<script>var ev = [];" +
            load("/a.js?150", "s.onload = function () { ev.push('a ok:' + log.join('+')) };") +
            load("/404.js", "s.onerror = function (e) { ev.push('404 ' + e.type) };") +
            load("http://127.0.0.1:1/x.js", "s.addEventListener('error', function () { ev.push('unreachable') });") +
            load("/b.js") +
            "document.addEventListener('DOMContentLoaded', function () { ev.push('dcl:' + log.length) });" +
            "addEventListener('load', function () { document.title = ev.join(',') + ';' + log.join('+') })</script>")
        // deterministic: insertion order, whatever the network does; `load` waits for all of them
        assertEquals("dcl:0,a ok:a,404 error,unreachable;a+b", title(p))
        assertTrue(logs.any { it == "js: fetch failed $base/404.js: HTTP 404" }, logs.joinToString("\n"))
        assertTrue(logs.any { it.startsWith("scripts: 6 found, 4 run, 4 inserted by scripts (2 run), 2 failed to fetch, 0 errors, ") }, logs.joinToString("\n"))
    }

    @Test fun liveLoadRunsAsyncScriptsAsTheyArriveAndOrderedOnesInOrder() {
        val base = server()
        val p = page(base, "<script>" + load("/slow.js?300") + load("/fast.js") +
            load("/slow2.js?300", "s.async = false;") + load("/fast2.js", "s.async = false;") +
            "addEventListener('load', function () { document.title = log.join(',') })</script>", live = true)
        val order = title(p).split(',')
        assertTrue(order.indexOf("fast") < order.indexOf("slow"), "async: as they arrive: $order")
        assertTrue(order.indexOf("slow2") < order.indexOf("fast2"), "async=false: insertion order: $order")
    }

    @Test fun aLoaderChainsScriptOnloadNextScript() {
        val base = server { ex -> when (ex.requestURI.path) {
            "/one.js" -> "log.push('one'); next('/two.js')"
            "/two.js" -> "log.push('two'); next('/three.x')"
            else -> null
        } }
        val p = page(base, "<script>function next(u) { var s = document.createElement('script'); s.src = u;" +
            "s.onload = function () { log.push('loaded ' + u) }; s.onerror = function () { log.push('failed ' + u); document.title = log.join(',') }; document.head.appendChild(s) }" +
            "next('/one.js')</script>")
        assertEquals("one,loaded /one.js,two,loaded /two.js,failed /three.x", title(p))
    }

    @Test fun capsLimitScriptInsertedScripts() {
        val p = page(server(), "<script>for (var i = 0; i < 5; i++) { var s = document.createElement('script'); s.src = '/n' + i + '.js';" +
            "s.onerror = function () { log.push('err') }; document.head.appendChild(s) }" +
            "addEventListener('load', function () { document.title = log.join(',') })</script>") { it.maxInsertedScripts = 3 }
        assertEquals("err,err,n0,n1,n2", title(p).split(',').sorted().joinToString(","))
        assertEquals(1, logs.count { it.startsWith("js: more than 3 script-inserted scripts") })
    }

    @Test fun aHangingScriptHostCannotHoldTheLoadPastItsDeadline() {
        val base = server()
        val t0 = System.nanoTime()
        val p = page(base, "<script>" + load("/hang") + "addEventListener('load', function () { document.title = 'loaded' })</script>") { it.scriptTimeoutMs = 1000 }
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 4000)
        assertEquals("loaded", title(p))
        assertTrue(logs.any { it.startsWith("js: gave up waiting for $base/hang") }, logs.joinToString("\n"))
    }

    @Test fun liveTimersInsertScriptsThatRunLaterAndStopScriptsAbandonsFetches() {
        val base = server()
        val p = page(base, "<script>setTimeout(function () { " + load("/later.js?50", "s.onload = function () { document.title = log.join(',') };") + " }, 200);" +
            "setTimeout(function () { " + load("/never.js?600", "s.onload = function () { document.title = 'never ran' };") + " }, 600)</script>", live = true)
        p.startTimers()
        waitFor(p) { title(p) == "later" }
        assertEquals("later", title(p))
        waitFor(p, 3000) { requests.get() >= 2 }   // never.js was requested ...
        p.stopScripts()                              // ... and abandoned while the server sleeps
        Thread.sleep(900)
        assertEquals("later", title(p))
        assertTrue(logs.any { it == "scripts: stopped (stopScripts())" }, logs.joinToString("\n"))
    }

    @Test fun documentWriteAddsParserScriptsAfterTheCurrentOne() {
        val p = page(server(), "<script>document.write('<p id=w>written</p><script src=\"/w.js\"><\\/script><script>log.push(\"inline \" + !!document.getElementById(\"w\"))<\\/script>')</script>" +
            "<script>log.push('next'); document.title = log.join(',')</script>")
        assertEquals("w,inline true,next", title(p))
        setTimeout(p)
    }
    private fun setTimeout(p: Page) {
        val q = page(server(), "<script>setTimeout(function () { document.write('<p>gone</p>'); document.title = 'still here' }, 1)</script>")
        assertEquals("still here", title(q))
        assertTrue(logs.any { it.startsWith("js: document.write ignored") })
    }

    @Test fun deferScriptsRunAfterTheOthersBeforeDomContentLoaded() {
        val p = page(server(), "<script defer src=/d1.js></script><script src=/s.js></script><script defer src=/d2.js></script><script>log.push('inline')</script>" +
            "<script>document.addEventListener('DOMContentLoaded', function () { document.title = log.join(',') })</script>")
        assertEquals("s,inline,d1,d2", title(p))
    }

    @Test fun scriptAttributesReflect() {
        val p = page(server(), "<script>var s = document.createElement('script'); var r = [s.async, s.defer, s.type, s.src];" +
            "s.async = false; r.push(s.async, s.hasAttribute('async')); s.src = 'x.js'; r.push(s.src.slice(-5)); r.push(document.scripts[0].async);" +
            "document.title = r.join(',')</script>")
        assertEquals("true,false,,,false,false,/x.js,false", title(p))
    }
}
