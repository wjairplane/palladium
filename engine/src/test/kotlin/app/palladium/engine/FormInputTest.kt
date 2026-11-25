package app.palladium.engine

import app.palladium.engine.browser.Tab
import app.palladium.engine.browser.TabListener
import app.palladium.engine.dom.Element
import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Timeout
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.*

/**
 * What a search box needs (Google's home page, found in the Google investigation): a textarea that gets `focus`, `input`, `keydown` and
 * `change` events as it is used, Enter that submits the form (or is left to the page when it prevents it), a `submit` event the page may cancel,
 * `form.submit()`/`requestSubmit()`, `FormData(form)`, and a GET navigation with the typed text.
 */
class FormInputTest {
    private val form = "<form id=f action=/search method=GET><input type=hidden name=src value=hp><textarea id=q name=q rows=1></textarea><button id=go type=submit>Go</button></form>"

    // ---- script-level APIs, in a page without a tab
    @Test fun canvasPreludeSurvivesAPolyfillReadingThePrototype() {
        val o = PageRun.lines("""
            var d = Object.getOwnPropertyDescriptor(HTMLElement.prototype, 'getContext');
            print(typeof HTMLElement.prototype.getContext); print(typeof document.createElement('canvas').getContext); print(typeof document.createElement('div').getContext);
        """)
        assertEquals(listOf("undefined", "function", "undefined"), o)
    }

    @Test fun cssStyleRuleExistsAndIsWhatInsertedRulesAre() {
        val o = PageRun.lines("""
            var st = document.createElement('style'); document.head.appendChild(st);
            st.sheet.insertRule('sentinel { color: red }', 0);
            var r = st.sheet.cssRules; var last = r[r.length - 1];
            print((last instanceof CSSStyleRule) + ' ' + last.selectorText + ' ' + (last instanceof CSSRule) + ' ' + last.type);
            st.sheet.insertRule('@media print { a { color: red } }', 0);
            var m = st.sheet.cssRules[0]; print((m instanceof CSSStyleRule) + ' ' + (m instanceof CSSRule) + ' ' + (m instanceof CSSMediaRule));
            try { new CSSStyleRule(); } catch (e) { print(e.name); }
        """)
        assertEquals(listOf("true sentinel true 1", "false true true", "TypeError"), o)
    }

    @Test fun messageChannelDeliversInOrderAsTasks() {
        val p = PageRun.page("<!doctype html><body><script>var got = []; var mc = new MessageChannel(); var sync = 'posted ';" +
            "mc.port1.onmessage = function (e) { got.push(e.data.n); if (got.length == 2) document.documentElement.setAttribute('data-mc', sync + got.join(',') + ' ' + (e instanceof MessageEvent) + ' ' + (e.target === mc.port1)); };" +
            "mc.port2.postMessage({n: 1}); mc.port2.postMessage({n: 2}); sync += got.length + ' ';</script></body>")
        assertEquals("posted 0 1,2 true true", p.doc.documentElement!!.getAttribute("data-mc"))
    }

    @Test fun formMembersAndFormData() {
        val o = PageRun.lines("""
            var f = document.getElementById('f'), q = document.getElementById('q');
            print([f.elements.length, f.elements.q === q, f.elements.src.value, q.form === f, f.method, f.action, typeof f.submit, typeof q.submit].join(' '));
            q.value = 'a b'; var fd = new FormData(f); print([...fd].map(function (p) { return p.join('=') }).join('&'));
            f.method = 'POST'; print(f.method);
        """, form, "https://example.test/home")
        assertEquals("3 true hp true get https://example.test/search function undefined", o[0])
        assertEquals("src=hp&q=a b", o[1])
        assertEquals("post", o[2])
    }

    @Test fun focusMovesWithEventsInBrowserOrder() {
        val o = PageRun.lines("""
            var a = document.createElement('input'), b = document.createElement('textarea'); document.body.append(a, b);
            var log = []; ['focus', 'blur', 'focusin', 'focusout'].forEach(function (t) { [a, b].forEach(function (x, i) { x.addEventListener(t, function (e) { log.push(t + (i ? 'B' : 'A') + (e.relatedTarget ? '>' + e.relatedTarget.localName : '')); }); }); });
            var bubbled = []; document.addEventListener('focusin', function (e) { bubbled.push(e.target.localName) }); document.addEventListener('focus', function (e) { bubbled.push('focus-bubbled') });
            a.focus(); print(document.activeElement === a); b.focus(); print(document.activeElement === b); b.blur(); print(document.activeElement === document.body);
            print(log.join(' ')); print(bubbled.join(' '));
            var d = document.createElement('div'); document.body.appendChild(d); d.focus(); print(document.activeElement === d);
            var h = document.createElement('input'); h.type = 'hidden'; document.body.appendChild(h); h.focus(); print(document.activeElement === h);
        """)
        assertEquals("true", o[0]); assertEquals("true", o[1]); assertEquals("true", o[2])
        assertEquals("focusA focusinA blurA>textarea focusoutA>textarea focusB>input focusinB>input blurB focusoutB", o[3])
        assertEquals("input textarea", o[4])
        assertEquals("false", o[5]); assertEquals("false", o[6])
    }

    @Test fun requestSubmitFiresACancelableSubmitEventAndRequiredFieldsBlockIt() {
        val p = PageRun.page("<!doctype html><body>$form<form id=g><input name=r required></form><script>" +
            "var n = []; var f = document.getElementById('f'); f.addEventListener('submit', function (e) { n.push(e.type + ':' + (e.submitter && e.submitter.id) + ':' + e.cancelable); e.preventDefault(); });" +
            "f.requestSubmit(document.getElementById('go')); f.requestSubmit();" +
            "var g = document.getElementById('g'); g.addEventListener('submit', function () { n.push('g submitted') }); g.requestSubmit(); n.push('valid=' + g.checkValidity());" +
            "document.documentElement.setAttribute('data-n', n.join(' '));</script></body>")
        assertEquals("submit:go:true submit:null:true valid=false", p.doc.documentElement!!.getAttribute("data-n"))
    }

    // ---- a live tab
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
    private val pages = ConcurrentHashMap<String, String>()
    private val requests = LinkedBlockingQueue<String>()
    private lateinit var server: HttpServer
    private lateinit var base: String
    private val tabs = ArrayList<Tab>()

    @BeforeTest fun start() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = java.util.concurrent.Executors.newCachedThreadPool()
        server.createContext("/") { ex ->
            requests.add(ex.requestMethod + " " + ex.requestURI.toString())
            val b = (pages[ex.requestURI.path] ?: "<title>${ex.requestURI.path.removePrefix("/")}</title>").toByteArray()
            ex.responseHeaders.add("Content-Type", "text/html"); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
        }
        server.start(); base = "http://127.0.0.1:${server.address.port}"
    }
    @AfterTest fun stop() { tabs.forEach { it.close() }; server.stop(0) }

    private fun waitFor(ms: Long = 10000, what: String = "", cond: () -> Boolean) { val end = System.currentTimeMillis() + ms; while (!cond() && System.currentTimeMillis() < end) Thread.sleep(5); assertTrue(cond(), "timed out waiting for $what; logs=${logs.takeLast(6)}") }

    private fun open(script: String, body: String = form): Tab {
        pages["/home"] = "<!doctype html><title>home</title><body>$body<script>window.ev = []; function note(x) { window.ev.push(x) }\n$script</script></body>"
        val t = Tab(platform, HttpClient().also { it.cacheEnabled = false }, object : TabListener {})
        t.javascriptEnabled = true; t.deviceWidth = 412.0; t.deviceHeight = 800.0
        tabs.add(t)
        t.load("$base/home")
        waitFor(what = "load") { !t.loading && t.page.tree != null }
        requests.clear()
        return t
    }
    private fun el(t: Tab, id: String) = t.page.doc.getElementById(id) as Element
    /** What the page noted so far (`window.ev`), read back through an attribute. */
    private fun events(t: Tab): String {
        t.page.doc.documentElement!!.removeAttribute("data-ev")
        t.page.evalHarness("document.documentElement.setAttribute('data-ev', window.ev.join(' '))")
        waitFor(what = "events") { t.page.doc.documentElement!!.hasAttribute("data-ev") }
        return t.page.doc.documentElement!!.getAttribute("data-ev") ?: ""
    }
    private fun nextRequest(ms: Long = 5000): String? = requests.poll(ms, TimeUnit.MILLISECONDS)

    private val tracing = "['focus', 'focusin', 'input', 'change', 'keydown', 'keypress', 'keyup', 'blur', 'submit'].forEach(function (t) { document.getElementById('q').addEventListener(t, function (e) { note(t + (e.inputType ? '/' + e.inputType : '') + (e.key ? '/' + e.key : '')) }) });"

    @Test fun typingFocusesFiresInputAndEnterSubmitsTheFormWithTheText() {
        val t = open("", "<form id=f action=/search method=GET><input type=hidden name=src value=hp><input id=q name=q><button id=go type=submit>Go</button></form>")
        t.typeInto(el(t, "q"), "cat dog")
        waitFor(what = "value") { el(t, "q").formValue == "cat dog" }
        t.pressEnter(el(t, "q"))
        assertEquals("GET /search?src=hp&q=cat+dog", nextRequest())
    }

    @Test fun pageSeesFocusInputAndKeyEventsInOrder() {
        val t = open(tracing + "document.getElementById('q').addEventListener('keydown', function (e) { if (e.key == 'Enter') e.preventDefault() });")
        t.typeInto(el(t, "q"), "x")
        t.pressEnter(el(t, "q"))
        waitFor(what = "key events") { events(t).contains("keyup/Enter") }
        assertEquals("focus focusin input/insertText keydown/Enter keypress/Enter keyup/Enter", events(t))
        assertNull(nextRequest(500), "Enter was prevented, the form must not be submitted")
        assertEquals(el(t, "q"), t.focused)
    }

    @Test fun aPageThatPreventsEnterCanSubmitTheFormItself() {
        val t = open("var q = document.getElementById('q'); q.addEventListener('keydown', function (e) { if (e.key == 'Enter') { e.preventDefault(); q.form.requestSubmit(); } });")
        t.typeInto(el(t, "q"), "kittens")
        t.pressEnter(el(t, "q"))
        assertEquals("GET /search?src=hp&q=kittens", nextRequest())
    }

    @Test fun enterInATextareaMakesALineBreakUnlessThePagePreventsIt() {
        val t = open("")
        var broke = 0
        t.typeInto(el(t, "q"), "a")
        t.pressEnter(el(t, "q")) { broke++ }
        waitFor(what = "newline callback") { broke == 1 }
        assertNull(nextRequest(300), "Enter in a textarea does not submit")
    }

    @Test fun enterInATextFieldClicksTheSubmitButtonSoItsHandlersRun() {
        val t = open("document.getElementById('go').addEventListener('click', function () { note('go-click') }); document.getElementById('f').addEventListener('submit', function () { note('submit') });",
            "<form id=f action=/search><input id=q name=q><button id=go>Go</button></form>")
        t.typeInto(el(t, "q"), "hi")
        t.pressEnter(el(t, "q"))
        assertEquals("GET /search?q=hi", nextRequest())
        assertTrue(logs.toList().any { it.startsWith("tap:") && it.contains("[enter in field]") })
    }

    @Test fun aCancelledSubmitEventStopsTheNavigation() {
        val t = open("document.getElementById('f').addEventListener('submit', function (e) { e.preventDefault(); note('cancelled') });")
        t.typeInto(el(t, "q"), "x")
        t.click(el(t, "go"))
        waitFor(what = "submit event") { events(t) == "cancelled" }
        assertNull(nextRequest(500))
        waitFor(what = "log") { logs.toList().any { it.contains("submit event cancelled") } }
    }

    @Test fun anEmptyRequiredFieldBlocksTheSubmit() {
        val t = open("", "<form id=f action=/search><input id=q name=q required><button id=go>Go</button></form>")
        t.click(el(t, "go"))
        waitFor(what = "log") { logs.toList().any { it.startsWith("form: not submitted") } }
        assertNull(nextRequest(300))
        t.typeInto(el(t, "q"), "ok")
        t.click(el(t, "go"))
        assertEquals("GET /search?q=ok", nextRequest())
    }

    @Test fun scriptClickOnASubmitButtonSubmitsAndFormSubmitSkipsTheEvent() {
        val t = open("document.getElementById('f').addEventListener('submit', function () { note('submit-event') });")
        t.page.evalHarness("document.getElementById('q').value = 'one'; document.getElementById('f').submit();")
        assertEquals("GET /search?src=hp&q=one", nextRequest())
    }

    @Test fun scriptClickOnASubmitButtonRunsTheDefaultAction() {
        val t = open("")
        t.page.evalHarness("document.getElementById('q').value = 'two'; document.getElementById('go').click();")
        assertEquals("GET /search?src=hp&q=two", nextRequest())
    }

    @Test fun changeFiresWhenTheFieldLosesFocusWithANewValueAndJsClickDoesNotFocus() {
        val t = open(tracing + "document.getElementById('f').insertAdjacentHTML('beforeend', '<input id=o>');")
        t.typeInto(el(t, "q"), "z")
        t.focus(el(t, "o"))
        waitFor(what = "events") { events(t).contains("change") }
        assertEquals("focus focusin input/insertText change blur", events(t))
    }

    @Test fun fromAScriptClickTheKeyboardIsNotOpened() {
        val opened = ArrayList<Element?>()
        pages["/home"] = "<!doctype html><title>h</title><body><input id=i></body>"
        val t = Tab(platform, HttpClient().also { it.cacheEnabled = false }, object : TabListener { override fun onFocusInput(tab: Tab, e: Element?) { opened.add(e) } })
        t.javascriptEnabled = true; tabs.add(t)
        t.load("$base/home"); waitFor(what = "load") { !t.loading && t.page.tree != null }
        t.page.evalHarness("document.getElementById('i').click()")
        Thread.sleep(500)
        assertTrue(opened.isEmpty(), "a script's click() must not show the keyboard")
        t.click(el(t, "i"))
        waitFor(what = "editor requested by a real tap") { opened.isNotEmpty() }
    }

    // ---- meta refresh (Google's noscript answer: "0;url=/httpservice/retry/enablejs")
    private fun openRaw(html: String, js: Boolean = true): Tab {
        pages["/r"] = html
        val t = Tab(platform, HttpClient().also { it.cacheEnabled = false }, object : TabListener {})
        t.javascriptEnabled = js; t.deviceWidth = 412.0; t.deviceHeight = 800.0
        tabs.add(t); t.load("$base/r")
        return t
    }

    @Test fun aMetaRefreshWithAUrlLoadsItAfterTheDelay() {
        openRaw("<!doctype html><meta http-equiv=refresh content=\"0.3; URL='/target?x=1'\"><p>moving")
        assertEquals("GET /r", nextRequest())
        assertEquals("GET /target?x=1", nextRequest())
    }

    @Test fun aMetaRefreshWithoutAUrlIsIgnored() {
        openRaw("<!doctype html><meta http-equiv=refresh content=\"0\"><p>same")
        assertEquals("GET /r", nextRequest())
        assertNull(nextRequest(800))
    }

    @Test fun aNoscriptRefreshIsFollowedOnlyWithoutScripts() {
        val html = "<!doctype html><body><noscript><meta content=\"0;url=/enablejs?sei=1\" http-equiv=refresh>Please click <a href=/enablejs>here</a></noscript><p>x"
        openRaw(html, js = false)
        assertEquals("GET /r", nextRequest())
        assertEquals("GET /enablejs?sei=1", nextRequest())
        requests.clear()
        openRaw(html, js = true)
        assertEquals("GET /r", nextRequest())
        assertNull(nextRequest(800), "with scripts on, the noscript is not parsed as markup")
    }
}
