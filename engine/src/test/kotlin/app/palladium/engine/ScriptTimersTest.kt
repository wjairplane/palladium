package app.palladium.engine

import app.palladium.engine.browser.Tab
import app.palladium.engine.browser.TabListener
import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import org.junit.jupiter.api.Timeout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

/** Timers in both modes: deterministic virtual clock for a bare Page, real time for a live one (short delays, generous tolerances). */
@Timeout(60)
class ScriptTimersTest {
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
    private val opened = ArrayList<Page>()

    @AfterTest fun cleanUp() { opened.forEach { it.shutdown() } }

    private fun page(js: String, live: Boolean = false, body: String = ""): Page {
        val p = Page(platform, HttpClient()).also { it.javascriptEnabled = true; it.liveScripts = live }
        opened.add(p)
        p.loadHtml("<head><title></title></head><body><p id=n>0</p>$body<script>$js</script></body>", "https://example.test/")
        return p
    }
    /** What the page's scripts last wrote to `#n`; read under the page monitor like layout does. */
    private fun n(p: Page): String = synchronized(p) { p.doc.getElementById("n")!!.textContent }
    private fun title(p: Page): String = synchronized(p) { p.doc.getElementsByTagName("title").firstOrNull()?.textContent ?: "" }
    private fun waitUntil(what: String, ms: Long = 5000, cond: () -> Boolean) {
        val end = System.nanoTime() + ms * 1_000_000
        while (!cond()) { if (System.nanoTime() > end) fail("timed out waiting for $what; log=${logs.takeLast(5)}"); Thread.sleep(5) }
    }
    private fun jsThreads(): Set<Thread> = Thread.getAllStackTraces().keys.filter { it.name == "palladium-js" && it.isAlive }.toSet()

    // ---------------------------------------------------------------- deterministic mode (a bare Page)
    @Test fun virtualClockRunsLongTimersWithoutWaiting() {
        val t0 = System.nanoTime()
        val p = page("setTimeout(function(){ document.getElementById('n').textContent = 'done' }, 2500)")
        assertEquals("done", n(p))
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 2000, "virtual timers must not really wait")
    }

    @Test fun virtualTimeIsBoundedAndConfigurable() {
        val js = "setTimeout(function(){ document.getElementById('n').textContent = 'late' }, 8000)"
        assertEquals("0", n(page(js)))
        val p = Page(platform, HttpClient()).also { it.javascriptEnabled = true; it.virtualTimerMs = 10_000; opened.add(it) }
        p.loadHtml("<body><p id=n>0</p><script>$js</script></body>", "https://example.test/")
        assertEquals("late", n(p))
    }

    @Test fun dateAndPerformanceFollowTheVirtualClock() {
        val p = page("var d0=Date.now(), p0=performance.now(); setTimeout(function(){ document.getElementById('n').textContent = (Date.now()-d0 >= 1990) + ',' + (performance.now()-p0 >= 1990) + ',' + (new Date().getTime()-d0 >= 1990) }, 2000)")
        assertEquals("true,true,true", n(p))
    }

    @Test fun framesRunInOrderAfterTimersWithATimestamp() {
        val p = page("var log=[]; requestAnimationFrame(function(ts){ log.push('raf:' + (typeof ts) + ':' + (ts > 0)); }); setTimeout(function(){ log.push('t0') }, 0); setTimeout(function(){ document.getElementById('n').textContent = log.join(',') }, 100)")
        assertEquals("t0,raf:number:true", n(p))
    }

    @Test fun cancelledTimersAndFramesNeverRun() {
        val p = page("var a=setTimeout(function(){ document.title='a' }, 10); clearTimeout(a); var f=requestAnimationFrame(function(){ document.title+='f' }); cancelAnimationFrame(f); var i=setInterval(function(){ document.title+='i'; clearInterval(i) }, 5)")
        assertEquals("i", title(p))
    }

    @Test fun intervalsAreBoundedInTheVirtualDrain() {
        val p = page("var c=0; setInterval(function(){ document.getElementById('n').textContent = ++c }, 10)")
        assertEquals("20", n(p))
    }

    @Test fun nestedZeroDelayTimersGetAFourMillisecondFloor() {
        // 3000 virtual ms: with a 4 ms floor after 5 levels a 0-delay chain makes at most ~750 runs; unclamped it would hit the 500 cap far sooner in time
        val p = page("var c=0, t=0; function f(){ c++; if (c < 30) setTimeout(f, 0); else document.getElementById('n').textContent = 'ok' } setTimeout(f, 0)")
        assertEquals("ok", n(p))
        val q = page("var start=performance.now(), c=0; function f(){ if (++c < 12) setTimeout(f, 0); else document.getElementById('n').textContent = Math.round(performance.now() - start) >= 28 ? 'floor' : 'nofloor' } setTimeout(f, 0)")
        assertEquals("floor", n(q))   // runs 7..12 each wait >= 4 ms
    }

    // ---------------------------------------------------------------- live mode
    @Test fun shortTimersRunBeforeFirstPaintInLiveModeAndLongOnesWait() {
        val p = page("setTimeout(function(){ document.title += 'a' }, 0); setTimeout(function(){ document.title += 'b' }, 60); setTimeout(function(){ document.title += 'c' }, 700)", live = true)
        assertEquals("ab", title(p))
        p.startTimers()
        val t0 = System.nanoTime()
        waitUntil("c") { title(p) == "abc" }
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue(ms in 300..4000, "700ms timer fired after ${ms}ms of waiting")
    }

    @Test fun nothingLiveRunsUntilTheTabStartsIt() {
        val p = page("setInterval(function(){ document.title += 'x' }, 200)", live = true)
        val before = title(p).length
        Thread.sleep(500)
        assertEquals(before, title(p).length)
    }

    @Test fun intervalsKeepRunningInRealTimeWithoutALimit() {
        val p = page("var c=0; setInterval(function(){ document.getElementById('n').textContent = ++c }, 10)", live = true)
        p.startTimers()
        waitUntil("more than 20 runs") { n(p).toInt() > 40 }
    }

    @Test fun dateAndPerformanceFollowRealTimeInLiveMode() {
        val p = page("var d0=Date.now(), p0=performance.now(); setTimeout(function(){ document.getElementById('n').textContent = Math.round(Date.now()-d0) + ',' + Math.round(performance.now()-p0) }, 400)", live = true)
        p.startTimers()
        waitUntil("timer") { n(p) != "0" }
        val (d, pf) = n(p).split(",").map { it.toInt() }
        assertTrue(d in 350..3000 && pf in 350..3000, "Date.now moved ${d}ms, performance.now ${pf}ms for a 400ms timer")
    }

    @Test fun nestedZeroDelayTimersDoNotSpinInLiveMode() {
        val p = page("var c=0; function f(){ document.getElementById('n').textContent = ++c; setTimeout(f, 0) } setTimeout(f, 0)", live = true)
        p.startTimers()
        Thread.sleep(600)
        val c = n(p).toInt()
        assertTrue(c in 20..400, "ran $c times in ~0.6 s")   // unclamped it would be tens of thousands
    }

    @Test fun framesRunAtMostSixtyTimesASecondWithIncreasingTimestamps() {
        val p = page("var c=0, last=0, ok=true; function f(ts){ if (ts <= last) ok = false; last = ts; document.getElementById('n').textContent = (++c) + ':' + ok; requestAnimationFrame(f) } requestAnimationFrame(f)", live = true)
        p.startTimers()
        Thread.sleep(500)
        val (c, ok) = n(p).split(":")
        assertEquals("true", ok)
        assertTrue(c.toInt() in 5..40, "$c frames in ~0.5 s")
    }

    @Test fun redrawsAreRequestedOnlyWhenTheDomChangedAndAtMostOncePerFrame() {
        val redraws = AtomicInteger()
        val p = Page(platform, HttpClient()).also { it.javascriptEnabled = true; it.liveScripts = true; opened.add(it); it.onInvalidate = { redraws.incrementAndGet() } }
        p.loadHtml("<body><p id=n>0</p><script>var c=0, q=0; setInterval(function(){ document.getElementById('n').textContent = ++c }, 4); setInterval(function(){ q++ }, 4)</script></body>", "https://example.test/")
        val before = redraws.get()
        p.startTimers()
        Thread.sleep(600)
        val count = redraws.get() - before
        assertTrue(n(p).toInt() > 40, "interval ran ${n(p)} times")
        assertTrue(count in 3..60, "$count redraws for ~0.6 s (at most one per 16 ms)")
    }

    @Test fun noRedrawWhenScriptsDoNotTouchTheDom() {
        val redraws = AtomicInteger()
        val p = Page(platform, HttpClient()).also { it.javascriptEnabled = true; it.liveScripts = true; opened.add(it); it.onInvalidate = { redraws.incrementAndGet() } }
        p.loadHtml("<body><script>var q=0; setInterval(function(){ q++ }, 5); function f(){ requestAnimationFrame(f) } f()</script></body>", "https://example.test/")
        p.startTimers()
        Thread.sleep(400)
        assertEquals(0, redraws.get())
    }

    @Test fun timersWaitWhileInvisibleAndResume() {
        val p = page("var c=0; setInterval(function(){ document.getElementById('n').textContent = ++c }, 10)", live = true)
        p.startTimers()
        waitUntil("running") { n(p).toInt() > 3 }
        p.setScriptsVisible(false)
        Thread.sleep(100)   // let a callback that was already due finish
        val frozen = n(p)
        Thread.sleep(300)
        assertEquals(frozen, n(p), "timers ran while invisible")
        p.setScriptsVisible(true)
        waitUntil("resumed") { n(p) != frozen }
    }

    @Test fun framesAlsoWaitWhileInvisible() {
        val p = page("var c=0; function f(){ document.getElementById('n').textContent = ++c; requestAnimationFrame(f) } requestAnimationFrame(f)", live = true)
        p.startTimers()
        waitUntil("running") { n(p).toInt() > 3 }
        p.setScriptsVisible(false)
        Thread.sleep(100)
        val frozen = n(p)
        Thread.sleep(300)
        assertEquals(frozen, n(p))
    }

    @Test fun shutdownStopsTimersAndTheThread() {
        val before = jsThreads()
        val p = page("var c=0; setInterval(function(){ document.getElementById('n').textContent = ++c }, 5)", live = true)
        p.startTimers()
        waitUntil("running") { n(p).toInt() > 3 }
        p.shutdown()
        Thread.sleep(150)
        val frozen = n(p)
        Thread.sleep(300)
        assertEquals(frozen, n(p))
        waitUntil("script thread gone", 3000) { (jsThreads() - before).isEmpty() }
    }

    @Test fun stopScriptsKillsTimersAndARunningCallback() {
        val p = page("setInterval(function(){ document.title += 'x' }, 5); setTimeout(function(){ while(true){} }, 300)", live = true, body = "")
        p.startTimers()
        assertTrue(p.scriptsBusy)
        Thread.sleep(500)   // the loop has been running since ~300 ms
        val t0 = System.nanoTime()
        p.stopScripts()
        assertFalse(p.scriptsBusy)
        Thread.sleep(200)
        val frozen = title(p)   // blocks if the script thread still holds the page, which would be the failure
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 1500)
        Thread.sleep(200)
        assertEquals(frozen, title(p))
    }

    @Test fun aRunawayTimerCallbackIsCutOffAndLaterTimersStillRun() {
        val cap = Page.longTaskCapMs; Page.longTaskCapMs = 500   // a visible page's callback may outrun its budget up to this cap
        try {
        val p = page("setTimeout(function(){ while(true){} }, 120); setTimeout(function(){ document.title = 'later' }, 900)", live = true)
        p.scriptBudgetMs = 300
        p.startTimers()
        waitUntil("later timer", 8000) { title(p) == "later" }
        } finally { Page.longTaskCapMs = cap }
        assertTrue(logs.any { it.startsWith("js: timer:") && it.contains("too long") }, "log=$logs")
    }

    @Test fun clickHandlersStillWorkInLiveMode() {
        val p = page("var c=0; setInterval(function(){ c++ }, 10); document.getElementById('b').addEventListener('click', function(){ document.title = 'clicked' })", live = true, body = "<button id=b>x</button>")
        p.startTimers()
        p.dispatchClick(synchronized(p) { p.doc.getElementById("b")!! })
        assertEquals("clicked", title(p))
    }

    @Test fun pageWithoutScriptsOrWithJsOffStartsNothing() {
        val before = jsThreads()
        val p = Page(platform, HttpClient()).also { it.liveScripts = true; opened.add(it) }
        p.loadHtml("<body><p>hi</p></body>", "https://example.test/")
        p.startTimers(); p.setScriptsVisible(false); p.stopScripts()
        assertFalse(p.scriptsBusy)
        // by identity: a thread of an earlier test that is still ending must not count; only a thread made now would
        assertEquals(emptySet(), jsThreads() - before)
        // and the page's own pool never made a thread at all
        p.scriptRunner()?.let { assertEquals(0, it.sharedExecutor.largestPoolSize, "a page without scripts made a script thread") }
    }

    // ---------------------------------------------------------------- through a Tab
    @Test fun aTabRunsTimersLiveRedrawsAndStopsThemWhenClosed() {
        val before = jsThreads()
        val redraws = AtomicInteger()
        val listener = object : TabListener { override fun onInvalidate(tab: Tab) { redraws.incrementAndGet() } }
        val tab = Tab(platform, HttpClient(), listener); tab.javascriptEnabled = true
        val html = "<body><p id=n>0</p><script>var c=0; setInterval(function(){ document.getElementById('n').textContent = ++c }, 20)</script></body>"
        tab.load("data:text/html;charset=utf-8," + java.net.URLEncoder.encode(html, "UTF-8").replace("+", "%20"))
        waitUntil("page loaded") { !tab.loading && tab.page.tree != null }
        val page = tab.page
        waitUntil("timer ticks") { n(page).toInt() > 5 }
        val seen = redraws.get()
        waitUntil("redraw requests keep coming") { redraws.get() > seen + 2 }
        assertTrue(tab.scriptsBusy)
        tab.visible = false
        Thread.sleep(100)
        val frozen = n(page)
        Thread.sleep(250)
        assertEquals(frozen, n(page))
        tab.visible = true
        waitUntil("resumed") { n(page) != frozen }
        tab.close()
        Thread.sleep(150)
        val last = n(page)
        Thread.sleep(300)
        assertEquals(last, n(page))
        waitUntil("script thread gone", 3000) { (jsThreads() - before).isEmpty() }
    }

    @Test fun navigatingAwayStopsTheOldPagesTimers() {
        val tab = Tab(platform, HttpClient(), null); tab.javascriptEnabled = true
        fun data(html: String) = "data:text/html;charset=utf-8," + java.net.URLEncoder.encode(html, "UTF-8").replace("+", "%20")
        tab.load(data("<body><p id=n>0</p><script>var c=0; setInterval(function(){ document.getElementById('n').textContent = ++c }, 10)</script></body>"))
        waitUntil("first page") { !tab.loading && tab.page.tree != null && tab.page.doc.getElementById("n") != null }
        val old = tab.page
        waitUntil("ticking") { n(old).toInt() > 3 }
        tab.load(data("<body><p>second</p></body>"))
        waitUntil("second page") { tab.page !== old && !tab.loading }
        Thread.sleep(150)
        val frozen = n(old)
        Thread.sleep(300)
        assertEquals(frozen, n(old), "the old page's timers kept running")
        tab.close()
    }
}
