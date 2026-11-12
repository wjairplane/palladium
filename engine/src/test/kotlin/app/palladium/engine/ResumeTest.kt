package app.palladium.engine

import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import kotlin.test.*

/** Coming back to the screen with nothing changed costs no resize event and no layout. */
class ResumeTest {
    private val platform = object : Platform {
        override val measurer = object : TextMeasurer {
            override fun width(text: String, font: FontSpec): Double = text.length * 8.0
            override fun ascent(font: FontSpec) = 12.0
            override fun descent(font: FontSpec) = 4.0
        }
        override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? = null
        override fun log(msg: String) {}
    }

    private fun page() = Page(platform, HttpClient()).also {
        it.javascriptEnabled = true
        it.loadHtml("<!doctype html><title>t</title><meta name=viewport content='width=device-width'><p id=p>text</p><script>var n = 0; addEventListener('resize', function () { n++; document.title = 'resized ' + n })</script>", "https://example.com/")
    }

    @Test fun theSameSizeAgainDoesNotFireResize() {
        val p = page()
        p.ensureLayout()
        p.deviceWidth = 400.0; p.deviceHeight = 800.0                 // what it already is
        p.deviceWidth = 400.004                                        // float noise from measuring the view again
        Thread.sleep(300)
        assertEquals("t", synchronized(p) { p.doc.getElementsByTagName("title").first().textContent })
        p.deviceWidth = 500.0                                          // a real change does
        val end = System.currentTimeMillis() + 3000
        while (System.currentTimeMillis() < end && synchronized(p) { p.doc.getElementsByTagName("title").first().textContent } == "t") Thread.sleep(10)
        assertEquals("resized 1", synchronized(p) { p.doc.getElementsByTagName("title").first().textContent })
    }

    @Test fun aDirtyPageWhoseTreeIsStillRightKeepsItsTree() {
        val p = page()
        val t = p.ensureLayout()
        p.dirty = true                                                // the host's viewport callback, same size
        assertSame(t, p.ensureLayout())
        assertFalse(p.dirty)
        p.deviceWidth = 500.0; p.dirty = true                         // a real change lays out again
        assertNotSame(t, p.ensureLayout())
    }
}
