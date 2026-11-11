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
}
