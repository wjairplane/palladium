package app.palladium.engine

import app.palladium.engine.js.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import app.palladium.engine.layout.*
import kotlin.test.*

/** Engine faults and JS errors in page scripts: what reaches the log, and that nothing else stops. */
class ScriptErrorsTest {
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
    /** A page whose realm has `boom()`: a native function that fails like an engine bug. */
    private fun page(html: String) = Page(platform, HttpClient()).also { p ->
        p.javascriptEnabled = true
        p.onRealmCreated = { r -> r.method(r.global, "boom", 0) { _, _, _ -> throw ClassCastException("test fault") } }
        p.loadHtml(html, "https://example.test/")
    }
    private fun title(p: Page) = p.doc.getElementsByTagName("title").firstOrNull()?.textContent ?: ""

    @Test fun engineFaultsEndOnlyTheirScriptOrCallback() {
        val p = page("<head><title></title></head><body><script>var log = []; boom(); log.push('not reached')</script>" +
            "<script>log.push('s2');" +
            "setTimeout(() => { boom() }, 5); setTimeout(() => log.push('t2'), 10);" +
            "addEventListener('load', () => boom()); addEventListener('load', () => log.push('load2'));" +
            "Promise.resolve().then(() => boom()); Promise.resolve().then(() => log.push('m2'));" +
            "requestAnimationFrame(() => boom()); requestAnimationFrame(() => log.push('f2'));" +
            "setTimeout(() => document.title = log.join(','), 50)</script></body>")
        assertEquals("s2,m2,load2,t2,f2", title(p))
        val faults = logs.filter { it.startsWith("js: engine error") }
        assertEquals(5, faults.size, logs.joinToString("\n"))
        // the first names the script and the Kotlin frame that threw
        assertTrue(faults[0].startsWith("js: engine error in inline#1: java.lang.ClassCastException: test fault [ScriptErrorsTest"), faults[0])
        assertTrue(faults.all { "ClassCastException: test fault" in it && "inline#" in it.substringAfter("] at ") }, faults.joinToString("\n"))
    }

    @Test fun privateMethodsNoLongerFault() {
        val p = page("<head><title></title></head><body><script>class A { #m() { return 'ok' } run() { return this.#m() } } document.title = new A().run()</script></body>")
        assertEquals("ok", title(p))
        assertTrue(logs.none { it.startsWith("js: engine") }, logs.joinToString("\n"))
    }

    private fun plain(html: String, js: Boolean = true) = Page(platform, HttpClient()).also { it.javascriptEnabled = js; it.loadHtml(html, "https://example.test/") }

    @Test fun messagesNameTheCalleeAndThePosition() {
        plain("<body><script>var el = {};\n  el.replaceChildren(1)</script><script>var w = {}; w.history.replaceState({}, '')</script>" +
            "<script>var o = {f: 1}; new o.f()</script></body>")
        val errs = logs.filter { it.startsWith("js error") }
        assertEquals("js error: TypeError: el.replaceChildren is not a function (inline#1:2:6)", errs[0])
        assertEquals("js error: TypeError: Cannot read properties of undefined (reading 'replaceState') (inline#2:1:23)", errs[1])
        assertEquals("js error: TypeError: o.f is not a constructor (inline#3:1:17)", errs[2])
    }

    @Test fun stacksNameFunctionsAndLines() {
        val p = plain("<head><title></title></head><body><script>function inner() { throw new Error('x') }\nfunction outer() { inner() }\n" +
            "try { outer() } catch (e) { document.title = e.stack.split('\\n').slice(0, 4).join('|') }\nouter()</script></body>")
        assertEquals("Error: x|    at inner (inline#1:1:26)|    at outer (inline#1:2:20)|    at inline#1:3:7", title(p))
        val err = logs.first { it.startsWith("js error") }
        assertEquals("js error: Error: x (inline#1:1:26)\n    at outer (inline#1:2:20)\n    at inline#1:4:1", err)
    }

    @Test fun onerrorAndErrorEventGetMessageSourceLineColumnAndError() {
        val p = plain("<head><title></title></head><body><script>var got = [];" +
            "window.onerror = function (m, f, l, c, e) { got.push([m, f, l, c, e && e.name].join('|')); return true };" +
            "addEventListener('error', function (e) { got.push([e.message, e.filename, e.lineno, e.colno, e.error.name].join('|')) });" +
            "setTimeout(function () { null.x }, 1); setTimeout(function () { document.title = got.join(' / ') }, 5)</script></body>")
        val one = "Uncaught TypeError: Cannot read properties of null (reading 'x')|inline#1|1|270|TypeError"
        assertEquals("$one / $one", title(p))
    }

    @Test fun unhandledRejectionsAreLoggedAndDispatched() {
        val p = plain("<head><title></title></head><body><script>" +
            "addEventListener('unhandledrejection', function (e) { document.title = 'ur:' + e.reason.message + ':' + (e.promise instanceof Promise) });" +
            "Promise.reject(new Error('nope')); Promise.reject(new Error('handled')).catch(function () {})</script></body>")
        assertEquals("ur:nope:true", title(p))
        assertEquals(listOf("js unhandled rejection: Error: nope (inline#1:1:154)"), logs.filter { it.startsWith("js unhandled") })
    }

    @Test fun repeatedErrorsAreCappedAndCounted() {
        plain("<body><script>for (var i = 0; i < 30; i++) setTimeout(function () { throw new Error('again') }, i)</script></body>")
        assertEquals(20, logs.count { it.startsWith("js error") })
        assertTrue(logs.any { it.startsWith("scripts: 1 found, 1 run, 30 errors (10 not shown), 0 timers pending, deterministic, ") }, logs.joinToString("\n"))
    }

    @Test fun summaryLineAlwaysSaysWhatHappened() {
        plain("<body><script>x</script></body>", js = false)
        assertEquals(listOf("scripts: off"), logs.filter { it.startsWith("scripts:") })
        logs.clear()
        plain("<body><p>no scripts</p><script type=text/template>{{x}}</script></body>")
        assertTrue(logs.single { it.startsWith("scripts:") }.startsWith("scripts: 1 found, 0 run, 1 skipped (type), 0 errors, "), logs.joinToString("\n"))
        logs.clear()
        plain("<body><script>setTimeout(function () {}, 100000)</script></body>")
        assertTrue(logs.single { it.startsWith("scripts:") }.startsWith("scripts: 1 found, 1 run, 0 errors, 1 timers pending, deterministic, "), logs.joinToString("\n"))
    }

    @Test fun onHandlerAttributesRunAndReturningFalseCancels() {
        val p = plain("<head><title></title></head><body><a id=a href=/x onclick=\"document.title = this.id + event.type; return false\">x</a><script></script></body>")
        assertTrue(p.dispatchClick(p.doc.getElementById("a")))
        assertEquals("aclick", title(p))
    }

    /** APIs whose absence stopped mobile Wikipedia's and BBC News's scripts. */
    @Test fun domApisThatRealSitesNeeded() {
        val p = plain("<head><title></title><style>p { color: red }</style></head><body><div id=d>x</div><script>var d = document.getElementById('d'), r = [];" +
            "d.hidden = 'until-found'; r.push(d.getAttribute('hidden'), d.hidden); d.hidden = false; r.push(d.hasAttribute('hidden'), d.hidden);" +
            "r.push(d instanceof HTMLElement, d instanceof Node, d instanceof HTMLDivElement, d instanceof HTMLIFrameElement, Node.ELEMENT_NODE, document instanceof Document);" +
            "r.push(document.implementation.createHTMLDocument('').body.nodeName);" +
            "var s = document.styleSheets[0]; s.insertRule('div { color: blue }', 1); r.push(s.cssRules.length, s.cssRules[1].cssText, document.querySelector('style').textContent.indexOf('blue') > 0);" +
            "document.title = r.join(',')</script></body>")
        assertEquals("until-found,until-found,false,false,true,true,true,false,1,true,BODY,2,div { color: blue },true", title(p))
    }
}
