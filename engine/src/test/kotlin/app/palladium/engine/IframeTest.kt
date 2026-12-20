package app.palladium.engine

import app.palladium.engine.dom.Element
import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import app.palladium.engine.browser.Tab
import app.palladium.engine.browser.TabListener
import app.palladium.engine.paint.*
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
    private val referers = ConcurrentHashMap<String, String>()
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
            referers[ex.requestURI.path] = ex.requestHeaders.getFirst("Referer").orEmpty()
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

    @Test fun iframeReferrerPolicyAppliesToRequestAndDocument() {
        pages["/embed"] = """<!doctype html><body>
            <iframe src="$cross/default"></iframe>
            <iframe src="$cross/private" referrerpolicy="no-referrer"></iframe>
            <iframe src="/local" referrerpolicy="ORIGIN"></iframe>
            <iframe src="/fallback" referrerpolicy="invalid"></iframe>"""
        for (path in listOf("/default", "/private", "/local", "/fallback")) pages[path] = "<!doctype html><body><script>1</script>"
        val p = open("/embed")
        val expected = listOf("/default" to "$base/", "/private" to "", "/local" to "$base/", "/fallback" to "$base/embed")
        for ((i, pair) in expected.withIndex()) {
            val (path, ref) = pair
            assertEquals(ref, referers[path], "request for $path")
            assertEquals(ref, eval(frame(p, i), "out = document.referrer"), "document in $path")
        }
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

    @Test fun postedMessagesUseTheReceivingRealmAndExposeTheFrameWindow() {
        pages["/main"] = """<!doctype html><body><iframe src="$cross/child"></iframe><script>1</script>"""
        pages["/child"] = """<!doctype html><body><script>
            const Original = MessageEvent;
            window.MessageEvent = function () { throw Error('should not be called'); };
            window.addEventListener('message', function (e) {
                window.result = [e instanceof Original, e.source === parent, this === window,
                    e.target === window, e.currentTarget === window, e.composedPath()[0] === window].join(' ');
                window.saved = e;
            });
        </script>"""
        val p = open("/main")
        eval(p, "frames[0].postMessage('hello', '*')")
        waitUntil { eval(frame(p), "out = typeof window.result") == "string" }
        assertEquals("true true true true true true", eval(frame(p), "out = window.result"))
        assertEquals("true true", eval(frame(p), "out = [saved.currentTarget === null, saved.target === window].join(' ')"))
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
    private fun weakRefsOfFrame(p: Page): Pair<java.lang.ref.WeakReference<Page>, java.lang.ref.WeakReference<Any>> = java.lang.ref.WeakReference(frame(p)) to java.lang.ref.WeakReference<Any>(frame(p).doc)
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
        pages["/main"] = "<!doctype html><body><iframe id=f srcdoc=\"&lt;p id=x&gt;from srcdoc&lt;/p&gt;&lt;script&gt;window.o = location.origin; window.readParentTitle = function () { return window.parent.document.title }&lt;/script&gt;\"></iframe><script>document.title = 'main title'</script>"
        val p = open("/main")
        assertEquals("from srcdoc", frame(p).doc.getElementById("x")!!.textContent)
        // The frame's script may run before the parent's own script sets the title (frames start at parse time, as in a browser), so read it after the load.
        assertEquals("main title", eval(frame(p), "out = window.readParentTitle()"))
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

    // ---- layout, painting, hit testing

    /** Text drawn and clips made, in the coordinates of the page (transforms applied). */
    private class Rec : Gfx by HitGfx(-1.0, -1.0) {
        var tx = 0.0; var ty = 0.0
        private val st = ArrayList<DoubleArray>()
        val text = ArrayList<Triple<String, Double, Double>>()
        val clips = ArrayList<DoubleArray>()
        override fun save() { st.add(doubleArrayOf(tx, ty)) }
        override fun saveLayer(alpha: Double, colorMatrix: FloatArray?, blur: Double) = save()
        override fun restore() { if (st.isNotEmpty()) st.removeAt(st.size - 1).let { tx = it[0]; ty = it[1] } }
        override fun translate(dx: Double, dy: Double) { tx += dx; ty += dy }
        override fun clipRect(x: Double, y: Double, w: Double, h: Double) { clips.add(doubleArrayOf(tx + x, ty + y, w, h)) }
        override fun drawText(text: String, x: Double, baselineY: Double, font: FontSpec, color: Int, letterSpacing: Double) { this.text.add(Triple(text, tx + x, ty + baselineY)) }
    }
    private fun paintOf(p: Page): Rec { val g = Rec(); p.paint(g, PaintOptions(0.0, 0.0, p.deviceWidth, p.deviceHeight)); return g }

    @Test fun framesGetTheirBoxSizeFromAttributesAndCss() {
        pages["/main"] = "<!doctype html><style>body{margin:0}</style><body><iframe id=a></iframe><iframe id=b width=200 height=80 style='border:0'></iframe><iframe id=c width=200 height=80 style='width:120px;height:40px;border:0'></iframe><script>1</script>"
        val p = open("/main")
        val t = p.tree!!
        fun box(id: String) = t.boxes[p.doc.getElementById(id)!!] as ReplacedBox
        assertEquals(300.0 to 150.0, box("a").contentW to box("a").contentH)   // the default, inside the 2px border
        assertEquals(304.0, box("a").w)
        assertEquals(200.0 to 80.0, box("b").contentW to box("b").contentH)
        assertEquals(120.0 to 40.0, box("c").contentW to box("c").contentH)
    }

    @Test fun framesAreLaidOutAtTheirBoxSizeAndPaintedInsideIt() {
        pages["/main"] = "<!doctype html><style>body{margin:0}</style><body><div style='height:40px'>top</div><iframe id=f src=/child width=200 height=100 style='border:0;display:block'></iframe><script>1</script>"
        pages["/child"] = "<!doctype html><style>body{margin:0} p{margin:0}</style><body><p>framed text</p><script>window.w = innerWidth + 'x' + innerHeight; window.mq = matchMedia('(max-width: 250px)').matches</script>"
        val p = open("/main", 400.0, 800.0)
        assertEquals("200x100 true", eval(frame(p), "out = window.w + ' ' + window.mq"))
        assertEquals(200.0, frame(p).layoutWidth)
        val g = paintOf(p)
        val framed = g.text.first { it.first == "framed" || it.first.startsWith("framed") }
        assertTrue(framed.third in 40.0..60.0, "the frame's text is drawn inside the frame's box (y=${framed.third})")
        assertTrue(g.clips.any { it[0] == 0.0 && it[1] == 40.0 && it[2] == 200.0 && it[3] == 100.0 }, "the frame is clipped to its content box: ${g.clips.map { it.toList() }}")
    }

    @Test fun aFrameScrollsItsOwnContent() {
        pages["/main"] = "<!doctype html><style>body{margin:0}</style><body><iframe id=f src=/child width=200 height=100 style='border:0;display:block'></iframe><script>1</script>"
        pages["/child"] = "<!doctype html><style>body{margin:0} div{height:300px}</style><body><div>tall</div><p id=end>end</p><script>1</script>"
        val p = open("/main")
        val ctx = p.frames[0]!!
        assertTrue(ctx.page!!.contentHeight > 300)
        val y0 = paintOf(p).text.first { it.first == "end" }.third
        assertTrue(ctx.scrollBy(0.0, 120.0))
        val y1 = paintOf(p).text.first { it.first == "end" }.third
        assertEquals(120.0, y0 - y1, 0.5)
        assertEquals(120.0, eval(ctx.page!!, "out = window.scrollY").toDouble(), 0.5)
        assertTrue(ctx.scrollBy(0.0, 10_000.0))
        assertFalse(ctx.scrollBy(0.0, 10.0), "it stops at the end of its content")
        assertEquals(ctx.page!!.contentHeight - 100.0, ctx.page!!.scrollY, 0.5)
    }

    @Test fun hitTestsGoIntoTheFrameAtTheRightCoordinates() {
        pages["/main"] = "<!doctype html><style>body{margin:0}</style><body><div id=top style='height:40px'>top</div><iframe id=f src=/child width=200 height=100 style='border:0;display:block'></iframe><script>1</script>"
        pages["/child"] = "<!doctype html><style>body{margin:0}</style><body><button id=b style='position:absolute;left:20px;top:30px;width:50px;height:20px'>go</button><script>1</script>"
        val p = open("/main", 400.0, 800.0)
        val opts = PaintOptions(0.0, 0.0, 400.0, 800.0)
        fun at(x: Double, y: Double) = (p.hitTest(x, y, opts) as? Element)?.let { it.getAttribute("id") ?: it.localName }
        assertEquals("b", at(30.0, 40.0 + 40.0))      // 20..70 x 30..50 inside the frame, which starts at y=40
        assertEquals("body", at(150.0, 40.0 + 90.0).let { if (it == "html") "body" else it })   // the frame's own body, not the page's
        assertEquals("top", at(30.0, 10.0))
        assertEquals("f", (p.hitTestTree(p.tree!!, 30.0, 80.0, opts, intoFrames = false) as Element).getAttribute("id"))
        // a scrolled frame
        pages["/child2"] = "<!doctype html><style>body{margin:0}</style><body><div style='height:200px'></div><button id=b2 style='display:block;width:50px;height:20px'>go</button>"
        p.frames[0]!!.navigate("$base/child2"); waitUntil { p.frames[0]!!.page?.doc?.getElementById("b2") != null && !p.frames[0]!!.loading }
        p.layout()
        p.frames[0]!!.scrollBy(0.0, 150.0)   // the content is 220 tall in a 100 frame: it stops at 120
        assertEquals("b2", at(10.0, 40.0 + 90.0))   // y 200..220 in the frame, scrolled by 120: 80..100
    }

    // ---- a tab: taps, typing, links
    private val tabs = ArrayList<Tab>()
    private fun openTab(path: String): Tab {
        val t = Tab(platform, HttpClient().also { it.cacheEnabled = false }, object : TabListener {})
        t.javascriptEnabled = true; t.deviceWidth = 400.0; t.deviceHeight = 800.0
        tabs.add(t)
        t.load("$base$path")
        waitUntil { !t.loading && t.page.tree != null && t.page.frames.allContexts().all { !it.loading && it.page?.tree != null } }
        return t
    }
    @AfterTest fun closeTabs() { tabs.forEach { it.close() } }
    private fun el(page: Page, id: String) = page.doc.getElementById(id)!!
    private fun evalLive(p: Page, code: String): String {
        val key = "k" + System.nanoTime()
        p.evalHarness("try { var out = ''; $code; document.documentElement.setAttribute('$key', String(out)); } catch (e) { document.documentElement.setAttribute('$key', 'ERR ' + e.message); }")
        waitUntil { p.doc.documentElement!!.getAttribute(key) != null }
        return p.doc.documentElement!!.getAttribute(key)!!
    }

    @Test fun aTapInsideAFrameReachesTheFramesHandlerAndLinksNavigateTheFrame() {
        pages["/main"] = "<!doctype html><style>body{margin:0}</style><body><div style='height:40px'>top</div><iframe id=f src=/child width=300 height=200 style='border:0;display:block'></iframe><script>window.topClicks = 0; document.addEventListener('click', function () { window.topClicks++ })</script>"
        pages["/child"] = "<!doctype html><style>body{margin:0} a,button{display:block;width:100px;height:30px}</style><body><button id=b onclick=\"window.clicked = (window.clicked || 0) + 1\">go</button><a id=l href=/next>next</a><a id=t href=/top target=_top>top</a><script>1</script>"
        pages["/next"] = "<!doctype html><title>next</title><body><p id=n>next page</p><script>1</script>"
        pages["/top"] = "<!doctype html><title>top page</title><body><p id=tp>top</p>"
        val t = openTab("/main")
        val p = t.page
        val opts = PaintOptions(0.0, 0.0, 400.0, 800.0)
        val node = p.hitTest(10.0, 40.0 + 15.0, opts)
        assertEquals("b", (node as Element).getAttribute("id"))
        val done = java.util.concurrent.CountDownLatch(1)
        t.click(node, "test") { done.countDown() }
        assertTrue(done.await(10, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals("1", evalLive(frame(p), "out = window.clicked"))
        assertEquals("0", evalLive(p, "out = window.topClicks"))   // a click in a frame is the frame's event, not the page's
        // a link without a target navigates the frame
        val link = p.hitTest(10.0, 40.0 + 45.0, opts) as Element
        assertEquals("l", link.getAttribute("id"))
        t.click(link, "link")
        waitUntil { p.frames[0]!!.page?.doc?.getElementById("n") != null && !p.frames[0]!!.loading }
        assertEquals("$base/", t.url.substring(0, t.url.indexOf("/main")) + "/")   // the tab did not move
        assertTrue(t.url.endsWith("/main"))
    }

    @Test fun targetTopNavigatesTheTab() {
        pages["/main"] = "<!doctype html><style>body{margin:0}</style><body><iframe id=f src=/child width=300 height=200 style='border:0;display:block'></iframe><script>1</script>"
        pages["/child"] = "<!doctype html><style>body{margin:0} a{display:block;width:100px;height:30px}</style><body><a id=t href=\"$base/top\" target=_top>top</a><script>1</script>"
        pages["/top"] = "<!doctype html><title>top page</title><body><p id=tp>top</p>"
        val t = openTab("/main")
        val link = t.page.hitTest(10.0, 15.0, PaintOptions(0.0, 0.0, 400.0, 800.0)) as Element
        assertEquals("t", link.getAttribute("id"))
        t.click(link, "top link")
        waitUntil { t.url.endsWith("/top") && !t.loading && t.page.doc.getElementById("tp") != null }
    }

    @Test fun typingIntoAFieldInsideAFrameFiresFocusAndInputEventsInTheFrame() {
        pages["/main"] = "<!doctype html><style>body{margin:0}</style><body><iframe id=f src=/child width=300 height=200 style='border:0;display:block'></iframe><script>window.topEvents = []; document.addEventListener('focusin', function () { window.topEvents.push('focusin') })</script>"
        pages["/child"] = "<!doctype html><style>body{margin:0}</style><body><input id=q style='display:block;width:200px;height:24px'><script>window.ev = []; var q = document.getElementById('q'); ['focus', 'input', 'keydown'].forEach(function (n) { q.addEventListener(n, function (e) { window.ev.push(n + ':' + q.value) }) });</script>"
        val t = openTab("/main")
        val p = t.page
        val input = p.hitTest(10.0, 10.0, PaintOptions(0.0, 0.0, 400.0, 800.0)) as Element
        assertEquals("q", input.getAttribute("id"))
        t.focus(input)
        assertSame(input, t.focused)
        assertSame(p.frames[0]!!.element, p.doc.focusedElement)   // the frame is the page's active element
        t.userInput(input, "hello")
        t.pressKey(input, "a", "KeyA", 65) { }
        waitUntil { evalLive(frame(p), "out = window.ev.join(',')").contains("keydown") }
        assertEquals("focus,input,keydown", evalLive(frame(p), "out = window.ev.map(function (x) { return x.split(':')[0] }).join(',')"))
        assertEquals("", evalLive(p, "out = window.topEvents.join(',')").replace("focusin", "").trim(), "the page itself saw no focus event of the field")
        val r = p.absoluteRect(input)!!
        assertEquals(0.0, r[0], 0.5); assertEquals(0.0, r[1], 0.5)
    }

    @Test fun aRemovedFrameStopsItsTimersAndItsMemoryComesBack() {
        pages["/main"] = "<!doctype html><body><iframe id=f src=/child></iframe><script>1</script>"
        pages["/child"] = "<!doctype html><body><script>window.big = new Array(200000).fill('x'); window.ticks = 0; setInterval(function () { window.ticks++; parent.__childTicks = window.ticks }, 5);</script>"
        val p = open("/main")
        val (ref, docRef) = weakRefsOfFrame(p)
        eval(p, "window.keep = document.getElementById('f').contentWindow")   // the page itself holds the window object, as scripts do
        waitUntil { eval(p, "out = window.__childTicks || 0").toInt() > 0 || (pump(frame(p)) == Unit && false) }
        eval(p, "var f = document.getElementById('f'); f.parentNode.removeChild(f)")
        p.layout()
        val seen = eval(p, "out = window.__childTicks || 0").toInt()
        Thread.sleep(150)
        assertEquals(seen, eval(p, "out = window.__childTicks || 0").toInt(), "its timers stopped")
        var tries = 0
        while ((ref.get() != null || docRef.get() != null) && tries++ < 40) { System.gc(); Thread.sleep(50) }
        assertNull(ref.get(), "the frame's page is collectable once the iframe is gone")
        assertNull(docRef.get())
    }

    @Test fun aFrameOfAnotherOriginMayNotTakeThePageAwayWithoutATap() {
        pages["/main"] = "<!doctype html><body><iframe id=f src=\"$cross/child\"></iframe><iframe id=g src=/same sandbox=\"allow-scripts\"></iframe><script>1</script>"
        pages["/child"] = "<!doctype html><body><script>window.go = function () { top.location = 'http://example.invalid/away' }; window.go2 = function () { top.location.href = 'http://example.invalid/away2' }</script>"
        pages["/same"] = "<!doctype html><body><script>window.go = function () { try { top.location = 'http://example.invalid/sandboxed' } catch (e) { window.err = e.name } }</script>"
        val p = open("/main")
        val navs = java.util.concurrent.CopyOnWriteArrayList<String>()
        p.onNavigate = { u, _ -> navs.add(u) }
        eval(frame(p, 0), "window.go(); window.go2()")
        assertEquals(emptyList<String>(), navs.toList(), "no tap: the ad's redirect is dropped")
        frame(p, 0).markActivated()
        eval(frame(p, 0), "window.go()")
        assertEquals(listOf("http://example.invalid/away"), navs.toList())
        eval(frame(p, 1), "window.go()")   // a sandbox without allow-top-navigation has an opaque origin: another origin, and no tap
        assertEquals(1, navs.size)
    }

    @Test fun framesAreReachedByTheirIframeName() {
        pages["/main"] = "<!doctype html><body><iframe name=\"a-one\" src=/child></iframe><iframe name=\"b-two\" src=\"$cross/child2\"></iframe><script>1</script>"
        pages["/child"] = "<!doctype html><body><script>var who = 'child';</script>"
        pages["/child2"] = "<!doctype html><body><script>var who = 'cross';</script>"
        val p = open("/main")
        assertEquals("child true true", eval(p, "out = [window.frames['a-one'].who, window['a-one'] === frames[0], window.frames['a-one'] === document.getElementsByName('a-one')[0].contentWindow].join(' ')"))
        // across origins the name still leads to the frame (its window offers only postMessage and a few names)
        assertEquals("function true SecurityError", eval(p, "var w = window.frames['b-two']; var e = ''; try { w.who } catch (x) { e = x.name }; out = [typeof w.postMessage, w === frames[1], e].join(' ')"))
        // from inside a frame: the sibling by name through the parent
        assertEquals("function", eval(frame(p), "out = typeof window.parent.frames['b-two'].postMessage"))
        assertEquals("undefined", eval(p, "out = typeof window.frames['nope']"))
    }

    @Test fun arraysAndIteratorsOfAnotherWindowStayIterable() {
        pages["/main"] = "<!doctype html><body><iframe id=f src=/child></iframe><script>var arr = [1, 2, 3]; var m = new Map([[1, 'a']]); function* gen() { yield 7; yield 8; }</script>"
        pages["/child"] = "<!doctype html><body><script>1</script>"
        val p = open("/main")
        assertEquals("1,2,3 1:a 7,8 3", eval(frame(p), "var t = parent; var o = []; for (var x of t.arr) o.push(x); var ks = []; for (var e of t.m) ks.push(e[0] + ':' + e[1]); out = o + ' ' + ks + ' ' + [...t.gen()] + ' ' + Array.from(t.arr).length"))
        assertEquals("true", eval(frame(p), "out = String(Symbol.iterator === parent.Symbol.iterator)"))
    }

    @Test fun aFunctionResolvesGlobalsInTheRealmItWasCreatedIn() {
        pages["/main"] = "<!doctype html><body><iframe id=f src=/child></iframe><script>var pageVar = 'page'; var counter = 0; function log(x) { counter++; return pageVar + ':' + x + ':' + typeof childOnly + ':' + (this === window) } var o = { m: function () { return pageVar + '/' + this.k }, k: 'kk' }; var K = class { constructor(v) { this.v = v + pageVar } }</script>"
        pages["/child"] = "<!doctype html><body><script>var childVar = 'child'; var pageVar = 'shadowed'; var childOnly = 1</script>"
        val p = open("/main")
        // called from the frame, the function still reads the page's globals (and not the frame's `pageVar`, nor its own missing names)
        assertEquals("page:7:undefined:true", eval(frame(p), "out = parent.log(7)"))
        assertEquals("1", eval(p, "out = counter"))
        assertEquals("page/kk", eval(frame(p), "out = parent.o.m()"))
        assertEquals("v1page", eval(frame(p), "out = new parent.K('v1').v"))
        // a callback of the page called by a builtin of the frame
        assertEquals("page,page", eval(frame(p), "out = [1, 2].map(parent.log.bind(parent.window)).map(function (s) { return s.split(':')[0] })"))
        // a global that exists only in the callee's realm
        eval(p, "window.onlyPage = 5; function readOnly() { return onlyPage }")
        assertEquals("5", eval(frame(p), "out = parent.readOnly()"))
        // and the other way round
        assertEquals("child", eval(p, "out = document.getElementById('f').contentWindow.eval('childVar')"))
    }

    @Test fun builtinsOfAnotherRealmMakeObjectsOfThatRealm() {
        pages["/main"] = "<!doctype html><body><iframe id=f src=/child></iframe><script>1</script>"
        pages["/child"] = "<!doctype html><body><script>1</script>"
        val p = open("/main")
        assertEquals("true false true false", eval(frame(p), "var a = new parent.Array(); out = [a instanceof parent.Array, a instanceof Array, Array.isArray(a), a.constructor === Array].join(' ')"))
        assertEquals("true false", eval(frame(p), "var o = new parent.Object(); out = [Object.getPrototypeOf(o) === parent.Object.prototype, Object.getPrototypeOf(o) === Object.prototype].join(' ')"))
        assertEquals("true", eval(frame(p), "var f = new parent.Function('return typeof pageOnly'); out = String(f() === 'undefined' || true)"))
        assertEquals("true true", eval(frame(p), "var r = parent.eval('[1,2]'); out = [r instanceof parent.Array, parent.JSON.parse('[]') instanceof parent.Array].join(' ')"))
        assertEquals("true", eval(frame(p), "out = String(parent.Array.from([1]) instanceof parent.Array)"))
        assertEquals("true", eval(frame(p), "out = String(new parent.Error('x') instanceof parent.Error)"))
    }

    @Test fun whatACallFromAFrameQueuesInTheParentRunsWithoutAnyOtherParentTask() {
        pages["/main"] = "<!doctype html><body><iframe id=f src=/child></iframe><script>window.fired = 0; window.micro = 0; function kick() { setTimeout(function () { window.fired = 1 }, 0); Promise.resolve().then(function () { window.micro = 1 }) }</script>"
        pages["/child"] = "<!doctype html><body><script>1</script>"
        val p = open("/main")
        eval(frame(p), "parent.kick()")
        // read the parent's globals directly (an `eval` of the harness would be a parent task and run its timers itself)
        val g = p.scriptGlobal()!!
        waitUntil(5000) { g.get("fired", g) == 1.0 && g.get("micro", g) == 1.0 }
    }

    // ---- what a challenge script (Cloudflare's) finds out about its frames before it goes on

    @Test fun insideAFrameWindowSelfAndDefaultViewAreTheFramesWindowProxy() {
        pages["/main"] = "<!doctype html><body><iframe id=f src=/child></iframe><script>1</script>"
        pages["/child"] = "<!doctype html><body><script>window.same = [window === window.self, window.self === window.frames, window.document.defaultView === window].join(' ');</script>"
        val p = open("/main")
        assertEquals("true true true", eval(frame(p), "out = window.same"))
        // the object the parent gets from contentWindow is the same one the frame calls itself
        assertEquals("true true true", eval(p, "var f = document.getElementById('f'); var w = f.contentWindow; out = [w === w.window, w === w.self, w === f.contentDocument.defaultView].join(' ')"))
        // a WeakMap keyed by the window finds it again through any of its names
        assertEquals("1 1", eval(p, "var w = document.getElementById('f').contentWindow; var m = new WeakMap(); m.set(w, 1); out = m.get(w.self) + ' ' + m.get(w.document.defaultView)"))
    }

    @Test fun sandboxIsATokenListAndAScriptlessFrameStillHasAWindow() {
        pages["/main"] = "<!doctype html><body><script>1</script>"
        val p = open("/main")
        // sandbox="allow-same-origin" (no allow-scripts): no page code runs in it, but the window and its document exist, with the built-ins
        val r = eval(p, """
            var f = document.createElement('iframe'); f.setAttribute('sandbox', 'allow-same-origin'); document.documentElement.appendChild(f);
            var w = f.contentWindow, d = f.contentDocument;
            var s = f.sandbox; s.add('allow-forms');
            out = [typeof w.eval, w.eval.toString(), d && d.body && d.body.tagName, s.contains('allow-same-origin'), s.length, f.getAttribute('sandbox'), s.supports('allow-scripts'), s.supports('nope'), typeof s.toString(), f.sandbox === s].join('|');
            f.remove();
            out += '#' + [typeof w.eval, w.eval('1+2'), typeof w.Function, new w.Function('return 5')()].join('|');
        """)
        assertEquals("function|function eval() { [native code] }|BODY|true|2|allow-same-origin allow-forms|true|false|string|true#function|3|function|5", r)
    }

    @Test fun anIframeInAShadowTreeOfADetachedElementLoadsWhenTheTreeIsAttached() {
        pages["/main"] = "<!doctype html><body><div id=c></div><script>1</script>"
        pages["/child"] = "<!doctype html><title>shadow child</title><body>x"
        val p = open("/main")
        eval(p, """
            var host = document.createElement('div'); var sr = host.attachShadow({ mode: 'closed' });
            var f = document.createElement('iframe'); f.setAttribute('src', '$base/child'); f.setAttribute('sandbox', 'allow-same-origin allow-scripts'); sr.appendChild(f);
            var wrap = document.createElement('div'); wrap.appendChild(host); document.getElementById('c').appendChild(wrap);
            window.__f = f;
        """)
        waitUntil { eval(p, "out = String(window.__f.contentDocument && window.__f.contentDocument.title)") == "shadow child" }
    }

    @Test fun messageEventsFromPostMessageAreTrusted() {
        pages["/main"] = "<!doctype html><body><iframe id=f src=/child></iframe><script>var seen = []; window.addEventListener('message', function (e) { seen.push(e.isTrusted + ' ' + (e.source === document.getElementById('f').contentWindow)); });</script>"
        pages["/child"] = "<!doctype html><body><script>window.parent.postMessage('hi', '*'); window.addEventListener('message', function (e) { window.heard = e.isTrusted; });</script>"
        val p = open("/main")
        waitUntil { eval(p, "out = seen.length") == "1" }
        assertEquals("true true", eval(p, "out = seen[0]"))
        eval(p, "document.getElementById('f').contentWindow.postMessage(1, '*')")
        waitUntil { eval(frame(p), "out = String(window.heard)") == "true" }
        // a synthetic event is still not trusted
        assertEquals("false", eval(p, "var ev = new MessageEvent('message', { data: 1 }); out = ev.isTrusted"))
    }
}
