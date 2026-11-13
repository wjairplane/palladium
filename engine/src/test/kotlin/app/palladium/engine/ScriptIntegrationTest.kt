package app.palladium.engine

import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import org.junit.jupiter.api.Timeout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

/** Layout geometry, page events and observers together with real-time timers, stopping and hiding (the two features combined). */
@Timeout(60)
class ScriptIntegrationTest {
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

    private fun page(body: String, js: String, live: Boolean = true, setup: (Page) -> Unit = {}): Page {
        val p = Page(platform, HttpClient()).also { it.javascriptEnabled = true; it.liveScripts = live; setup(it); opened.add(it) }
        p.loadHtml("<!doctype html><head><meta name=viewport content='width=device-width'><title></title><style>body,p{margin:0}</style></head><body><p id=n>0</p>$body<script>$js</script><script>document.title += '|after'</script></body>", "https://example.test/")
        return p
    }
    private fun title(p: Page) = synchronized(p) { p.doc.getElementsByTagName("title").firstOrNull()?.textContent ?: "" }
    private fun text(p: Page, id: String) = synchronized(p) { p.doc.getElementById(id)?.textContent ?: "" }
    private fun waitUntil(what: String, ms: Long = 5000, cond: () -> Boolean) {
        val end = System.nanoTime() + ms * 1_000_000
        while (!cond()) { if (System.nanoTime() > end) fail("timed out waiting for $what; log=${logs.takeLast(6)}"); Thread.sleep(5) }
    }

    @Test fun scrollEventsAndIntersectionObserverWorkWhileTimersRun() {
        val redraws = AtomicInteger()
        val moves = java.util.Collections.synchronizedList(ArrayList<Pair<Double, Double>>())
        val p = page("<div style='height:3000px'></div><div id=far style='height:50px'></div><p id=s>-</p><p id=io>-</p><div style='height:3000px'></div>",
            "var c=0; setInterval(function(){ document.getElementById('n').textContent = ++c }, 10);" +
            "document.addEventListener('scroll', function(){ document.getElementById('s').textContent = 'scroll:' + scrollY });" +
            "new IntersectionObserver(function(es){ es.forEach(function(e){ document.getElementById('io').textContent = e.isIntersecting + ':' + Math.round(e.boundingClientRect.top) }) }).observe(document.getElementById('far'));" +
            "setTimeout(function(){ scrollTo(0, 2900) }, 1500)") { it.onInvalidate = { redraws.incrementAndGet() }; it.onScrollRequest = { x, y -> moves.add(x to y) } }
        assertEquals("false:3019", text(p, "io"))   // reported before first paint: far below the 800px viewport
        p.startTimers()
        waitUntil("timers") { text(p, "n").toInt() > 5 }
        p.scrollY = 2500.0                           // the host scrolled
        waitUntil("scroll event") { text(p, "s") == "scroll:2500" }
        waitUntil("intersection") { text(p, "io") == "true:519" }
        waitUntil("script scroll reached the host") { moves.contains(0.0 to 2900.0) }
        waitUntil("script scroll reached the script") { text(p, "s") == "scroll:2900" }
        val r = redraws.get()
        waitUntil("redraws keep coming for the DOM changes") { redraws.get() > r + 2 }
        assertTrue(logs.none { it.startsWith("js error") }, logs.toString())
    }

    @Test fun observersAreRecheckedAfterATimerMovesTheTargetAndUnchangedPagesCostNoLayout() {
        val p = page("<div id=box style='margin-top:3000px;height:40px'></div><p id=io>-</p><p id=ro>-</p>",
            "var q=0; setInterval(function(){ q++ }, 5);" +   // busy but never touches the DOM
            "var box = document.getElementById('box');" +
            "new IntersectionObserver(function(es){ document.getElementById('io').textContent = String(es[es.length-1].isIntersecting) }).observe(box);" +
            "new ResizeObserver(function(es){ document.getElementById('ro').textContent = es[0].contentRect.height }).observe(box);" +
            "setTimeout(function(){ box.style.marginTop = '10px'; box.style.height = '60px' }, 250)")
        waitUntil("first reports") { text(p, "io") == "false" && text(p, "ro") == "40" }
        p.startTimers()
        waitUntil("re-check after the timer moved it") { text(p, "io") == "true" && text(p, "ro") == "60" }
        Thread.sleep(50)
        val layouts = p.scriptLayouts
        Thread.sleep(300)                            // ~60 timer runs, no DOM change
        assertEquals(layouts, p.scriptLayouts, "layouts while nothing changed")
    }

    @Test fun stopScriptsEndsEventDelivery() {
        val p = page("<div style='height:3000px'></div>", "var k=0; document.addEventListener('scroll', function(){ document.getElementById('n').textContent = ++k }); setInterval(function(){}, 20)")
        p.startTimers()
        p.scrollY = 100.0
        waitUntil("first scroll") { text(p, "n") == "1" }
        p.stopScripts()
        p.scrollY = 200.0; p.deviceWidth = 500.0
        Thread.sleep(300)
        assertEquals("1", text(p, "n"))
        assertFalse(p.scriptsBusy)
    }

    @Test fun eventsForAHiddenPageWaitAndArriveOnceWhenItShows() {
        val p = page("<div style='height:3000px'></div>",
            "var k=0, r=0; document.addEventListener('scroll', function(){ document.getElementById('n').textContent = (++k) + ':' + scrollY + ':' + r });" +
            "addEventListener('resize', function(){ r++ })")
        p.startTimers()
        p.setScriptsVisible(false)
        for (y in 1..30) p.scrollY = y * 10.0       // a burst while hidden
        p.deviceWidth = 500.0
        Thread.sleep(300)
        assertEquals("0", text(p, "n"))
        p.setScriptsVisible(true)
        waitUntil("held events") { text(p, "n").startsWith("1:300:") }
        Thread.sleep(150)
        assertEquals("1:300:0", text(p, "n"), "one coalesced scroll event, before the resize that was held after it")
    }

    @Test fun layoutThrashingIsStoppedByTheBudgetAndTheRestOfThePageRuns() {
        val rows = (1..300).joinToString("") { "<div class=r>row $it with some text to wrap around</div>" }
        val t0 = System.nanoTime()
        val p = page("<div id=a>x</div>$rows", "var a = document.getElementById('a'), i=0; for(;;){ a.style.width = (i++ % 300) + 'px'; a.offsetWidth }", live = false) { it.scriptBudgetMs = 400 }
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue(ms < 5000, "thrashing script ran ${ms}ms")
        assertEquals("|after", title(p))
        assertTrue(logs.any { it.contains("too long") }, logs.toString())
        assertTrue(p.scriptLayouts > 1)
    }

    @Test fun stopScriptsInterruptsThrashingInATimer() {
        val rows = (1..300).joinToString("") { "<div>row $it with some text to wrap around</div>" }
        val p = page("<div id=a>x</div>$rows", "var a = document.getElementById('a'); setTimeout(function(){ console.log('thrashing'); var i=0; for(;;){ a.style.width = (i++ % 300) + 'px'; document.getElementById('n').textContent = i; a.offsetWidth } }, 300)") { it.scriptBudgetMs = 60_000 }
        p.startTimers()
        waitUntil("thrashing") { logs.contains("console: thrashing") }   // (the loop holds the page monitor: don't read the DOM yet)
        Thread.sleep(200)
        val layouts = p.scriptLayouts
        assertTrue(layouts > 3, "$layouts layouts")
        val t0 = System.nanoTime()
        p.stopScripts()
        val frozen = text(p, "n")                   // waits for the page monitor: the loop must have let go
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 2000)
        Thread.sleep(200)
        assertEquals(frozen, text(p, "n"))
    }

    @Test fun aClickWhileATimerCallbackRunsDoesNotBlockTheCaller() {
        val p = page("<button id=b>x</button>", "setTimeout(function(){ while(true){} }, 200); document.getElementById('b').addEventListener('click', function(){ document.title = 'clicked' })") { it.scriptBudgetMs = 8000 }
        val b = synchronized(p) { p.doc.getElementById("b") }
        p.startTimers()
        Thread.sleep(400)                            // the loop is running, with a 4 s callback budget
        val t0 = System.nanoTime()
        val prevented = p.dispatchClick(b)
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertFalse(prevented)
        assertTrue(ms < 1000, "click waited ${ms}ms")
        assertTrue(logs.any { it.contains("click handled without them") }, logs.toString())
    }

    @Test fun eventFrameAndPerformanceTimesShareOneClock() {
        val live = page("", "requestAnimationFrame(function(ts){ var e = new Event('x'), now = performance.now(); document.getElementById('n').textContent = (ts <= now) + ',' + (e.timeStamp <= now) + ',' + (now - ts < 1000) + ',' + (now - e.timeStamp < 1000) })")
        live.startTimers()
        waitUntil("frame") { text(live, "n") != "0" }
        assertEquals("true,true,true,true", text(live, "n"))
        // deterministic: all of them jump with the virtual clock
        val det = page("", "var e0 = new Event('a'); setTimeout(function(){ var e = new Event('b'); document.getElementById('n').textContent = (e.timeStamp - e0.timeStamp >= 1990) + ',' + (performance.now() >= 1990) }, 2000)", live = false)
        assertEquals("true,true", text(det, "n"))
    }

    @Test fun innerScrollersSendScrollEvents() {
        val p = page("<div id=box style='height:100px;overflow:auto'><div style='height:1000px'></div></div>",
            "var box = document.getElementById('box'), k = 0; box.addEventListener('scroll', function(){ document.getElementById('n').textContent = (++k) + ':' + box.scrollTop });" +
            "document.addEventListener('scroll', function(){ document.title = 'page scrolled' })")
        p.startTimers()
        val box = synchronized(p) { p.doc.getElementById("box")!! }
        synchronized(p) { box.scrollTop = 120.0 }; p.boxScrolled(box)       // a finger on the box (PageView)
        waitUntil("host scroll") { text(p, "n") == "1:120" }
        synchronized(p) { box.scrollTop = 130.0 }; p.boxScrolled(box); synchronized(p) { box.scrollTop = 140.0 }; p.boxScrolled(box)
        waitUntil("coalesced") { text(p, "n").endsWith(":140") }
        val js = page("<div id=box style='height:100px;overflow:auto'><div style='height:1000px'></div></div>",
            "var box = document.getElementById('box'); box.addEventListener('scroll', function(){ document.getElementById('n').textContent = 'js:' + box.scrollTop }); box.scrollTop = 300", live = false)
        assertEquals("js:300", text(js, "n"))
        assertFalse(title(p).startsWith("page scrolled"), "a box's scroll event doesn't bubble to the document")
    }

    @Test fun observerReportsComeRightAfterTheCallbackThatCausedThemNotAfterLaterTimers() {
        val js = "var a = document.getElementById('a'), o = document.getElementById('n'); o.textContent = '';" +
            "new ResizeObserver(function(e){ o.textContent += ' ro:' + e[0].contentRect.width }).observe(a);" +
            "setTimeout(function(){ a.style.width = '300px'; o.textContent += ' t1' }, 500); setTimeout(function(){ o.textContent += ' t2' }, 600)"
        assertEquals(" ro:120 t1 ro:300 t2", text(page("<div id=a style='width:120px;height:10px'></div>", js, live = false), "n"))
    }

    @Test fun deterministicObserversDoNotKeepVirtualTimeRunning() {
        val p = page("<div id=box style='height:10px'></div>",
            "var c=0, box = document.getElementById('box'); new ResizeObserver(function(){}).observe(box); function f(){ box.style.height = (10 + (++c % 50)) + 'px'; document.getElementById('n').textContent = c; setTimeout(f, 50) } f()", live = false)
        val first = text(p, "n").toInt()
        Thread.sleep(400)
        val later = text(p, "n").toInt()
        assertTrue(later <= first + 70, "virtual timers kept running after load: $first -> $later")   // 3000 virtual ms is ~60 runs
        Thread.sleep(300)
        assertEquals(later, text(p, "n").toInt(), "the script thread is still spinning")
    }
}
