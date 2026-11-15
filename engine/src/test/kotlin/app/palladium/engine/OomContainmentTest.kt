package app.palladium.engine

import app.palladium.engine.browser.Tab
import app.palladium.engine.browser.TabListener
import app.palladium.engine.js.*
import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import org.junit.jupiter.api.Timeout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

/** An OutOfMemoryError on an engine thread (the profiler's sampler, a script task, any guarded thread) must leave the app and its tabs running. */
@Timeout(60)
class OomContainmentTest {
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

    private fun waitFor(ms: Long = 10_000, f: () -> Boolean) { val end = System.currentTimeMillis() + ms; while (!f() && System.currentTimeMillis() < end) Thread.sleep(5) }

    /** Runs [body] with a default uncaught-exception handler that counts what reaches it (what would be the app's crash report). */
    private fun <T> counting(body: (AtomicInteger) -> T): T {
        val prev = Thread.getDefaultUncaughtExceptionHandler(); val n = AtomicInteger()
        Thread.setDefaultUncaughtExceptionHandler { _, _ -> n.incrementAndGet() }
        try { return body(n) } finally { Thread.setDefaultUncaughtExceptionHandler(prev) }
    }

    private fun resetProfiler() { Profiler.enabled = false; Profiler.tickHook = null; Profiler.forceTight = null; Profiler.samplerFailures = 0 }

    @Test fun profilerSurvivesAnOutOfMemoryErrorWhileSampling() = counting { uncaught ->
        try {
            Profiler.enabled = true; Profiler.samplerFailures = 0
            Profiler.watch(Thread.currentThread())
            val thrown = AtomicInteger()
            Profiler.tickHook = { if (thrown.getAndIncrement() == 0) throw OutOfMemoryError("test: reading a stack trace") }
            val s = Profiler.begin("oom test")
            assertNotNull(s)
            waitFor { Profiler.samplerFailures == 1 }
            assertEquals(1, Profiler.samplerFailures)
            // the sampler's thread ended quietly: nothing reached the default handler, and its session gives no report, only the notice
            val lines = Profiler.end(s, 0)
            assertEquals(0, uncaught.get())
            assertEquals(1, lines.size, lines.toString())
            assertTrue(lines[0].startsWith("profiler: stopped after OutOfMemoryError"), lines[0])
            // a later session starts a new sampler (first failure only) and samples again
            val s2 = Profiler.begin("again")
            assertNotNull(s2)
            Thread.sleep(150)
            val again = Profiler.end(s2, 0)
            assertTrue(again.any { it.startsWith("profile: again") }, again.toString())
            assertEquals(0, uncaught.get())
            // the second failure turns it off for the process
            Profiler.samplerFailures = 1; thrown.set(0)
            val s3 = Profiler.begin("third")
            waitFor { Profiler.samplerFailures == 2 }
            Profiler.end(s3, 0)
            assertNull(Profiler.begin("never"))
            assertEquals(0, uncaught.get())
        } finally { resetProfiler() }
    }

    @Test fun profilerDropsItsSamplesAndStaysOffWhileTheHeapIsTight() {
        try {
            Profiler.enabled = true
            Profiler.forceTight = true
            assertNull(Profiler.begin("tight"), "no session while the heap is nearly full")
            Profiler.forceTight = false
            Profiler.watch(Thread.currentThread())
            val s = Profiler.begin("squeezed")
            assertNotNull(s)
            Thread.sleep(100)
            Profiler.forceTight = true   // pressure arrives mid-session: the sampler frees what it holds, the report is skipped
            Thread.sleep(1300)
            assertEquals(emptyList(), Profiler.end(s, 0))
        } finally { resetProfiler() }
    }

    @Test fun anOutOfMemoryErrorInATimerStopsThePageNotTheTab() {
        val p = Page(platform, HttpClient()).also { pg ->
            pg.javascriptEnabled = true
            pg.onRealmCreated = { r -> r.method(r.global, "oom", 0) { _, _, _ -> throw OutOfMemoryError("test") } }
        }
        p.loadHtml("<!doctype html><body><p id=a>hi</p><script>setTimeout(function(){ oom() }, 5); setTimeout(function(){ document.getElementById('a').textContent = 'later' }, 50)</script>", "https://example.test/")
        assertTrue(logs.any { it.contains("out of memory, page scripts stopped") }, logs.toString())
        val t = p.ensureLayout()   // the page can still be laid out and painted
        assertNotNull(t)
        assertFalse(p.scriptsBusy)
        p.shutdown()
    }

    @Test fun anOutOfMemoryErrorThatEndsAnEngineThreadStopsTheScriptsAndTellsTheTab() = counting { uncaught ->
        val f = java.io.File.createTempFile("oom2", ".html").also { it.writeText("<!doctype html><body><p>hello</p><script>setInterval(function(){}, 20)</script>"); it.deleteOnExit() }
        val told = AtomicInteger(); val finished = AtomicInteger()
        val tab = Tab(platform, HttpClient(), object : TabListener {
            override fun onLoadFinished(tab: Tab) { finished.incrementAndGet() }
            override fun onOutOfMemory(tab: Tab, where: String) { told.incrementAndGet() }
        })
        tab.javascriptEnabled = true
        try {
            tab.load(f.toURI().toString())
            waitFor { finished.get() == 1 }
            assertEquals(1, finished.get(), logs.toString())
            waitFor { tab.scriptsBusy }
            assertTrue(tab.scriptsBusy)
            // an engine thread dies of an OutOfMemoryError: contained, the page's scripts stop, the listener hears of it
            val th = Memory.guard(Thread({ throw OutOfMemoryError("test") }, "palladium-test-thread"))
            th.start(); th.join()
            waitFor { told.get() >= 1 }
            assertTrue(told.get() >= 1)
            assertEquals(0, uncaught.get(), "no crash")
            assertFalse(tab.scriptsBusy)
            // and the tab loads the next page
            tab.load(f.toURI().toString())
            waitFor { finished.get() == 2 }
            assertEquals(2, finished.get())
            assertTrue(tab.page.doc.body != null)
            // an ordinary exception on a guarded thread still reaches the default handler (the app's crash report)
            val bad = Memory.guard(Thread({ throw IllegalStateException("bug") }, "palladium-test-thread"))
            bad.start(); bad.join()
            assertEquals(1, uncaught.get())
        } finally { tab.close() }
    }
}
