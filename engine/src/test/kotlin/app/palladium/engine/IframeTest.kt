package app.palladium.engine

import app.palladium.engine.dom.Element
import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import app.palladium.engine.paint.PaintOptions
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.*

/**
 * Real browsing contexts for `<iframe>`: each frame has its own document, script realm and layout, on the page's one script thread; windows
 * talk through `parent`, `top`, `frames`, `contentWindow` and `postMessage`, with the same-origin rules.
 */
class IframeTest {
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
    private val pages = ConcurrentHashMap<String, String>()
    private val headers = ConcurrentHashMap<String, Map<String, String>>()
    private lateinit var server: HttpServer
    private lateinit var other: HttpServer
    /** Same server, same origin as the pages' own. */
    private lateinit var base: String
    /** A second server: another origin. */
    private lateinit var cross: String
    private val opened = ArrayList<Page>()

    private fun serve(s: HttpServer) {
        s.executor = java.util.concurrent.Executors.newCachedThreadPool()
        s.createContext("/") { ex ->
            val b = (pages[ex.requestURI.path] ?: "<title>${ex.requestURI.path.removePrefix("/")}</title>").toByteArray()
            ex.responseHeaders.add("Content-Type", if (ex.requestURI.path.endsWith(".js")) "text/javascript" else "text/html")
            headers[ex.requestURI.path]?.forEach { (k, v) -> ex.responseHeaders.add(k, v) }
            ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
        }
        s.start()
    }
    @BeforeTest fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0); serve(server); base = "http://127.0.0.1:${server.address.port}"
        other = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0); serve(other); cross = "http://127.0.0.1:${other.address.port}"
    }
    @AfterTest fun stop() { opened.forEach { it.release() }; server.stop(0); other.stop(0) }

    private fun open(path: String, w: Double = 400.0, h: Double = 800.0): Page {
        val p = Page(platform, HttpClient().also { it.cacheEnabled = false })
        p.javascriptEnabled = true; p.deviceWidth = w; p.deviceHeight = h
        opened.add(p)
        p.load("$base$path")
        p.layout()
        return p
    }
    /** Runs [code] in [p]'s own window and returns what it assigned to `out` (a string). */
    private fun eval(p: Page, code: String): String {
        val key = "r" + System.nanoTime()
        p.evalHarness("try { var out = ''; $code; document.documentElement.setAttribute('$key', String(out)); } catch (e) { document.documentElement.setAttribute('$key', 'ERR ' + e.name + ': ' + e.message); }")
        return p.doc.documentElement!!.getAttribute(key) ?: "(no answer) " + synchronized(logs) { logs.takeLast(5) }
    }
    private fun frame(p: Page, i: Int = 0): Page = p.frames[i]!!.page!!

    @Test fun sameOriginFrameHasItsOwnDocumentAndRealm() {
        pages["/main"] = "<!doctype html><title>main</title><body><iframe id=f src=/child></iframe><script>var mainVar = 1;</script>"
        pages["/child"] = "<!doctype html><title>child</title><body><p id=p>hello</p><script>var childVar = 2; document.title = 'child ' + (window.parent !== window) + ' ' + (window.top === window.parent) + ' ' + (typeof mainVar);</script>"
        val p = open("/main")
        assertEquals(1, p.frames.size)
        assertEquals("child true true undefined", frame(p).doc.title ?: frame(p).title)
        assertEquals("child 2 hello", eval(p, "var w = document.getElementById('f').contentWindow; var d = document.getElementById('f').contentDocument; out = d.title.split(' ')[0] + ' ' + w.childVar + ' ' + d.getElementById('p').textContent"))
        assertEquals("1 true", eval(p, "var w = document.getElementById('f').contentWindow; out = w.parent.mainVar + ' ' + (w.parent === window)"))
    }

    @Test fun crossOriginFrameIsReachedOnlyThroughTheAllowedNames() {
        pages["/main"] = "<!doctype html><body><iframe id=f src=\"$cross/child\"></iframe><script>1</script>"
        pages["/child"] = "<!doctype html><body><script>var secret = 42; window.top.name; </script>"
        val p = open("/main")
        assertEquals("null", eval(p, "out = String(document.getElementById('f').contentDocument)"))
        assertEquals("SecurityError", eval(p, "try { document.getElementById('f').contentWindow.secret } catch (e) { out = e.name }"))
        assertEquals("SecurityError", eval(p, "try { document.getElementById('f').contentWindow.document } catch (e) { out = e.name }"))
        assertEquals("SecurityError", eval(p, "try { document.getElementById('f').contentWindow.location.href } catch (e) { out = e.name }"))
        assertEquals("function false 0 true", eval(p, "var w = document.getElementById('f').contentWindow; out = [typeof w.postMessage, w.closed, w.length, w.parent === window].join(' ')"))
        // the frame, looking out: the page is another origin too
        val inner = frame(p)
        val r = eval(inner, "try { window.parent.mainSecret } catch (e) { out = e.name }")
        assertEquals("SecurityError", r)
    }

    @Test fun postMessageRoundTripWithOriginAndSource() {
        pages["/main"] = "<!doctype html><body><iframe id=f src=\"$cross/child\"></iframe><script>var got = []; window.addEventListener('message', function (e) { got.push(e.data.reply + '|' + e.origin + '|' + (e.source === document.getElementById('f').contentWindow)); });</script>"
        pages["/child"] = "<!doctype html><body><script>window.addEventListener('message', function (e) { window.heard = e.data.q + '|' + e.origin + '|' + (e.source === window.parent); e.source.postMessage({reply: e.data.q * 2}, e.origin); });</script>"
        val p = open("/main")
        eval(p, "document.getElementById('f').contentWindow.postMessage({q: 21}, '*')")
        waitUntil { eval(p, "out = got.length") == "1" }
        assertEquals("42|$cross|true", eval(p, "out = got[0]"))
        assertEquals("21|$base|true", eval(frame(p), "out = window.heard"))
    }

    @Test fun postMessageTargetOriginMismatchIsDropped() {
        pages["/main"] = "<!doctype html><body><iframe id=f src=\"$cross/child\"></iframe><script>1</script>"
        pages["/child"] = "<!doctype html><body><script>window.n = 0; window.addEventListener('message', function () { window.n++ });</script>"
        val p = open("/main")
        eval(p, "var w = document.getElementById('f').contentWindow; w.postMessage('a', 'http://example.invalid'); w.postMessage('b', '$cross'); w.postMessage('c', '*')")
        waitUntil { eval(frame(p), "out = window.n") == "2" }
        Thread.sleep(150)
        assertEquals("2", eval(frame(p), "out = window.n"))
    }

    @Test fun messageDataIsClonedIntoTheReceiversRealm() {
        pages["/main"] = "<!doctype html><body><iframe id=f src=/child></iframe><script>1</script>"
        pages["/child"] = "<!doctype html><body><script>window.addEventListener('message', function (e) { var d = e.data; window.res = [Array.isArray(d.list), d.list instanceof Array, d instanceof Object, d.when instanceof Date, d.when.getTime(), d.self === d, d.map instanceof Map, d.map.get('k')].join(' '); });</script>"
        val p = open("/main")
        eval(p, "var o = {list: [1, 2], when: new Date(5000), map: new Map([['k', 'v']])}; o.self = o; document.getElementById('f').contentWindow.postMessage(o, '*'); o.list.push(3)")
        waitUntil { eval(frame(p), "out = window.res || ''") != "" }
        assertEquals("true true true true 5000 true true v", eval(frame(p), "out = window.res"))
        assertEquals("DataCloneError", eval(p, "try { document.getElementById('f').contentWindow.postMessage({f: function () {}}, '*') } catch (e) { out = e.name }"))
    }

    @Test fun messagePortsAreTransferred() {
        pages["/main"] = "<!doctype html><body><iframe id=f src=/child></iframe><script>1</script>"
        pages["/child"] = "<!doctype html><body><script>window.addEventListener('message', function (e) { var port = e.ports[0]; if (!port) return; window.sawPorts = e.ports.length; port.onmessage = function (m) { port.postMessage('echo:' + m.data); }; });</script>"
        val p = open("/main")
        eval(p, "window.mc = new MessageChannel(); window.back = []; mc.port1.onmessage = function (e) { back.push(e.data) }; document.getElementById('f').contentWindow.postMessage('hi', '*', [mc.port2]); mc.port1.postMessage('ping')")
        waitUntil { pump(p); pump(frame(p)); eval(p, "out = back.length") == "1" }
        assertEquals("echo:ping", eval(p, "out = back[0]"))
        assertEquals("1", eval(frame(p), "out = window.sawPorts"))
    }

    /** A deterministic page runs its timers after events: a message to itself is the nudge. */
    private fun pump(p: Page) { eval(p, "window.postMessage('pump', '*')") }
    private fun waitUntil(ms: Long = 8000, cond: () -> Boolean) { val end = System.currentTimeMillis() + ms; while (!cond() && System.currentTimeMillis() < end) Thread.sleep(20); assertTrue(cond(), "timed out; logs=${synchronized(logs) { logs.takeLast(8) }}") }

    @Test fun scriptMadeBlankFrameHasASynchronousDocumentAndLoadEvents() {
        pages["/main"] = "<!doctype html><body><script>" +
            "var f = document.createElement('iframe'); f.id = 'made'; window.loads = 0; f.addEventListener('load', function () { window.loads++ }); document.body.appendChild(f);" +
            "var w = f.contentWindow; var d = f.contentDocument; window.sync = [w !== null, typeof w.document, d.readyState === 'complete', d.body !== null, w.parent === window].join(' ');" +
            "d.open(); d.write('<!doctype html><html><body><p id=w>written</p><script>window.ranInside = 1 + 1<\\/script></body></html>'); d.close();" +
            "window.afterWrite = f.contentDocument.getElementById('w').textContent + ' ' + f.contentWindow.ranInside;" +
            "</script>"
        val p = open("/main")
        assertEquals("true object true true true", eval(p, "out = window.sync"))
        assertEquals("written 2", eval(p, "out = window.afterWrite"))
        assertEquals("written", frame(p).doc.getElementById("w")!!.textContent)
        waitUntil { eval(p, "out = window.loads") == "1" }
    }

    @Test fun framesIndexLengthNameAndFrameElement() {
        pages["/main"] = "<!doctype html><body><iframe id=a name=first src=/a></iframe><iframe id=b name=second src=\"$cross/b\"></iframe><script>1</script>"
        pages["/a"] = "<!doctype html><body><script>window.myName = window.name; window.fe = window.frameElement && window.frameElement.id; window.sib = window.parent.frames.length + ' ' + (window.parent.frames[0] === window.parent.frames['0']);</script>"
        pages["/b"] = "<!doctype html><body><script>window.fe = String(window.frameElement);</script>"
        val p = open("/main")
        assertEquals("2 true", eval(p, "out = window.length + ' ' + (window.frames[0] === document.getElementById('a').contentWindow)"))
        assertEquals("first a 2 true", eval(frame(p, 0), "out = [window.myName, window.fe, window.sib].join(' ')").let { r -> r })
        assertEquals("null", eval(frame(p, 1), "out = window.fe"))
        assertEquals("true", eval(p, "out = window.frames[1] === document.getElementById('b').contentWindow"))
    }

    @Test fun changingSrcNavigatesAndRemovingTheIframeStopsIt() {
        pages["/main"] = "<!doctype html><body><iframe id=f src=/one></iframe><script>1</script>"
        pages["/one"] = "<!doctype html><title>one</title><body><script>window.id = 'one'; window.ticks = 0; setInterval(function () { window.ticks++ }, 10);</script>"
        pages["/two"] = "<!doctype html><title>two</title><body><script>window.id = 'two'</script>"
        val p = open("/main")
        val first = frame(p)
        assertEquals("one", eval(p, "out = document.getElementById('f').contentWindow.id"))
        eval(p, "document.getElementById('f').src = '/two'")
        waitUntil { p.frames[0]!!.page !== first && !p.frames[0]!!.loading }
        assertEquals("two", eval(p, "out = document.getElementById('f').contentWindow.id"))
        val second = frame(p)
        eval(p, "var f = document.getElementById('f'); f.parentNode.removeChild(f)")
        p.layout()
        assertEquals(0, p.frames.size)
        assertTrue(second.doc.owner === second)
        assertEquals("null", eval(p, "var f = document.getElementById('f'); out = String(f)"))
    }

    @Test fun srcdocShowsItsMarkupWithTheParentsOrigin() {
        pages["/main"] = "<!doctype html><body><iframe id=f srcdoc=\"&lt;p id=x&gt;from srcdoc&lt;/p&gt;&lt;script&gt;window.o = location.origin; window.got = window.parent.document.title&lt;/script&gt;\"></iframe><script>document.title = 'main title'</script>"
        val p = open("/main")
        assertEquals("from srcdoc", frame(p).doc.getElementById("x")!!.textContent)
        assertEquals("main title", eval(frame(p), "out = window.got"))
        assertEquals("from srcdoc", eval(p, "out = document.getElementById('f').contentDocument.getElementById('x').textContent"))
    }

    @Test fun sandboxWithoutAllowScriptsRunsNoScriptsAndWithoutAllowSameOriginIsOpaque() {
        pages["/main"] = "<!doctype html><body><iframe id=nojs sandbox src=/child></iframe><iframe id=opaque sandbox=allow-scripts src=/child></iframe><iframe id=same sandbox=\"allow-scripts allow-same-origin\" src=/child></iframe><script>1</script>"
        pages["/child"] = "<!doctype html><body><script>window.ran = 'yes'; window.o = (function () { try { return window.parent.document.title === '' ? 'parent readable' : 'parent readable' } catch (e) { return e.name } })();</script><p id=p>x</p>"
        val p = open("/main")
        val nojs = p.frames[0]!!.page!!; val opaque = p.frames[1]!!.page!!; val same = p.frames[2]!!.page!!
        assertFalse(nojs.javascriptEnabled)
        assertEquals("null", nojs.origin()); assertEquals("null", opaque.origin()); assertEquals(base, same.origin())
        assertEquals("yes", eval(opaque, "out = window.ran"))
        assertEquals("SecurityError", eval(opaque, "out = window.o"))
        assertEquals("parent readable", eval(same, "out = window.o"))
        // the opaque frame is another origin even though its URL is ours
        assertEquals("null", eval(p, "out = String(document.getElementById('opaque').contentDocument)"))
        assertEquals("object", eval(p, "out = typeof document.getElementById('same').contentDocument"))
        assertEquals("p", nojs.doc.getElementById("p")!!.id)
    }

    @Test fun nestingAndCountAreLimited() {
        pages["/nest"] = "<!doctype html><body><iframe src=/nest></iframe><script>1</script>"
        val p = open("/nest")
        var depth = 0; var cur: Page? = p
        while (cur != null) { val c = cur.frames[0]?.takeIf { !it.blocked }; cur = c?.page; if (cur != null) depth++ }
        assertEquals(FrameLimits.MAX_DEPTH, depth)
        pages["/many"] = "<!doctype html><body>" + "<iframe></iframe>".repeat(40) + "<script>1</script>"
        val q = open("/many")
        assertEquals(40, q.frames.size)
        assertEquals(FrameLimits.MAX_FRAMES, q.frames.allContexts().count { !it.blocked })
        assertEquals("null", eval(q, "out = String(document.getElementsByTagName('iframe')[39].contentWindow)"))
        assertEquals("object", eval(q, "out = typeof document.getElementsByTagName('iframe')[0].contentWindow"))
    }
}
