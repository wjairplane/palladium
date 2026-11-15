package app.palladium.engine

import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import kotlin.test.*

/** Cleared timers must not stay queued (with their closures) until their due time: debounce and idle timers re-arm a long timeout on every event. */
class TimerQueueTest {
    private val platform = object : Platform {
        override val measurer = object : TextMeasurer {
            override fun width(text: String, font: FontSpec): Double = text.length * 8.0
            override fun ascent(font: FontSpec) = 12.0
            override fun descent(font: FontSpec) = 4.0
        }
        override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? = null
    }
    private fun queueSize(p: Page): Int {
        val sr = p.javaClass.getDeclaredField("scripts").also { it.isAccessible = true }.get(p)!!
        return (sr.javaClass.getDeclaredField("timers").also { it.isAccessible = true }.get(sr) as Collection<*>).size
    }

    @Test fun reArmedLongTimeoutsDoNotPileUp() {
        val p = Page(platform, HttpClient()).also { it.javascriptEnabled = true }
        p.loadHtml("<!doctype html><body><script>var t = 0, fired = 0, keep = [];" +
            "for (var i = 0; i < 20000; i++) { clearTimeout(t); t = setTimeout(function () { fired++ }, 600000 + i) }" +
            "for (var j = 0; j < 30; j++) keep.push(setTimeout(function () { window.kept = (window.kept || 0) + 1 }, 700000 + j));</script>", "https://example.test/")
        val n = queueSize(p)
        assertTrue(n < 2000, "queued timers after 20000 re-arms: $n")
        assertTrue(n >= 31, "live timers are kept: $n")
        p.shutdown()
    }

    @Test fun timersStillFireAfterAPurge() {
        val p = Page(platform, HttpClient()).also { it.javascriptEnabled = true }
        p.loadHtml("<!doctype html><title>x</title><body><script>var live = setTimeout(function () { document.title = 'fired' }, 50);" +
            "var t = 0; for (var i = 0; i < 3000; i++) { clearTimeout(t); t = setTimeout(function () {}, 500000) }</script>", "https://example.test/")
        assertEquals("fired", p.doc.getElementsByTagName("title").first().textContent)
        p.shutdown()
    }
}
