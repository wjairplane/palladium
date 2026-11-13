package app.palladium.engine

import app.palladium.engine.browser.Tab
import app.palladium.engine.browser.TabListener
import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import org.junit.jupiter.api.Timeout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

/** What happens when memory runs out in a layout or a load, and the bounds of the text-measure cache. */
@Timeout(60)
class MemoryGuardTest {
    private val logs = java.util.Collections.synchronizedList(ArrayList<String>())
    @Volatile private var failMeasures = 0
    private val platform = object : Platform {
        override val measurer = object : TextMeasurer {
            override fun width(text: String, font: FontSpec): Double { if (failMeasures > 0) { failMeasures--; throw OutOfMemoryError("test") }; return text.length * 8.0 }
            override fun ascent(font: FontSpec) = 12.0
            override fun descent(font: FontSpec) = 4.0
        }
        override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? = null
        override fun log(msg: String) { logs.add(msg) }
    }

    @Test fun layoutOutOfMemoryKeepsTheLastTreeAndStopsScripts() {
        val p = Page(platform, HttpClient()).also { it.javascriptEnabled = true }
        p.loadHtml("<!doctype html><body><p id=a>hello</p><script>setInterval(function(){}, 1000)</script>", "https://example.test/")
        val first = p.ensureLayout()
        synchronized(p) { p.doc.getElementById("a")!!.setAttribute("style", "font-size:20px"); p.dirty = true }
        failMeasures = 1
        val again = p.ensureLayout()   // the layout runs out of memory: no exception, the old tree stays
        assertSame(first, again)
        assertFalse(p.dirty)
        assertTrue(logs.any { it.startsWith("memory: out of memory in layout") }, logs.toString())
        p.shutdown()
    }

    @Test fun loadOutOfMemoryEndsAsAFailedLoad() {
        val f = java.io.File.createTempFile("oom", ".html").also { it.writeText("<!doctype html><body><p>hello world</p>"); it.deleteOnExit() }
        val failed = AtomicInteger(); val finished = AtomicInteger()
        val tab = Tab(platform, HttpClient(), object : TabListener {
            override fun onLoadFailed(tab: Tab, url: String, error: String) { failed.incrementAndGet() }
            override fun onLoadFinished(tab: Tab) { finished.incrementAndGet() }
        })
        try {
            failMeasures = 1
            tab.load(f.toURI().toString())
            val end = System.currentTimeMillis() + 15_000
            while (failed.get() == 0 && System.currentTimeMillis() < end) Thread.sleep(10)
            assertEquals(1, failed.get(), logs.toString())
            assertFalse(tab.loading)
            // and the tab still works afterwards
            tab.load(f.toURI().toString())
            while (finished.get() == 0 && System.currentTimeMillis() < end) Thread.sleep(10)
            assertEquals(1, finished.get())
        } finally { tab.close() }
    }

    @Test fun measureCacheStaysBoundedByFontsAndWords() {
        var calls = 0
        val c = MeasureCache({ t, _ -> calls++; t.length.toDouble() }, { doubleArrayOf(1.0, 1.0) }, maxPerFont = 10, maxFonts = 4)
        val fonts = (1..20).map { FontSpec(listOf("sans-serif"), it.toDouble(), 400, false) }
        for (f in fonts) for (w in 0 until 50) c.width("w$w", f)
        val sizes = java.lang.reflect.Field::class.java.let { _ -> c.javaClass.getDeclaredField("widths").also { it.isAccessible = true }.get(c) as Map<*, *> }
        assertTrue(sizes.size <= 4, "fonts kept: ${sizes.size}")
        assertTrue(sizes.values.all { (it as Map<*, *>).size <= 10 })
    }
}
