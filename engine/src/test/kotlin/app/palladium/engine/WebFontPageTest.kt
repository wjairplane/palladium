package app.palladium.engine

import app.palladium.engine.font.*
import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import app.palladium.engine.paint.*
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Timeout
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.*

/** Web fonts in a page: loaded only when text needs them, laid out with their real metrics, one relayout per batch, freed with the page. */
@Timeout(60)
class WebFontPageTest {
    /** Measures web fonts with the advances of the registered font files; everything else 8 px per character. */
    class SfntMeasurer : TextMeasurer {
        val widthCalls = java.util.concurrent.atomic.AtomicInteger()
        val fonts = ConcurrentHashMap<Long, Sfnt>(); val unregistered = java.util.Collections.synchronizedList(ArrayList<Long>())
        override fun width(text: String, font: FontSpec): Double {
            widthCalls.incrementAndGet()
            val k = font.families.firstOrNull()?.let { WebFontKey.parse(it) } ?: return text.length * 8.0
            val f = fonts[k.id] ?: return -1.0
            var w = 0.0; var i = 0
            while (i < text.length) { val cp = text.codePointAt(i); w += f.advanceUnits(cp) * font.size / f.unitsPerEm; i += Character.charCount(cp) }
            return w
        }
        override fun ascent(font: FontSpec) = 12.0
        override fun descent(font: FontSpec) = 4.0
        override fun registerFont(id: Long, sfnt: ByteArray): Boolean { fonts[id] = Sfnt.parse(sfnt); return true }
        override fun unregisterFont(id: Long) { fonts.remove(id); unregistered.add(id) }
    }

    private val measurer = SfntMeasurer()
    private val logs = java.util.Collections.synchronizedList(ArrayList<String>())
    private val platform = object : Platform {
        override val measurer = this@WebFontPageTest.measurer
        override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? = null
        override fun log(msg: String) { logs.add(msg) }
    }
    private val requests = java.util.Collections.synchronizedList(ArrayList<String>())
    private val servers = ArrayList<HttpServer>()
    private val pages = ArrayList<Page>()
    @AfterTest fun stop() { pages.forEach { it.shutdown() }; servers.forEach { it.stop(0) } }
    private fun res(n: String) = WebFontPageTest::class.java.getResourceAsStream("/fonts/$n")!!.readBytes()

    /** Serves /f/<resource name> from the test resources; paths with `?acao=*` carry CORS headers. */
    private fun server(acao: Boolean = false): String {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.executor = java.util.concurrent.Executors.newCachedThreadPool()
        s.createContext("/") { ex ->
            val path = ex.requestURI.path; requests.add(path)
            val name = path.removePrefix("/f/")
            val body = if (path.startsWith("/f/")) try { res(name) } catch (e: Exception) { null } else null
            if (body == null) ex.sendResponseHeaders(404, -1)
            else { if (acao) ex.responseHeaders.add("Access-Control-Allow-Origin", "*"); ex.responseHeaders.add("Content-Type", "font/woff2"); ex.sendResponseHeaders(200, body.size.toLong()); ex.responseBody.write(body) }
            ex.close()
        }
        s.start(); servers.add(s)
        return "http://127.0.0.1:${s.address.port}"
    }

    private fun page(html: String, base: String): Page = Page(platform, HttpClient()).also { pages.add(it); it.loadHtml(html, "$base/index.html") }
    private fun waitFor(what: String, cond: () -> Boolean) { val end = System.currentTimeMillis() + 10000; while (!cond()) { if (System.currentTimeMillis() > end) fail("timed out: $what; log ${logs.takeLast(5)}"); Thread.sleep(10) } }
    private fun width(p: Page, id: String): Double { val t = p.ensureLayout(); return t.boxes[p.doc.getElementById(id)!!]!!.w }

    @Test fun webFontChangesWidthAndRelayoutsOnce() {
        val base = server()
        val p = page("""<style>
            @font-face { font-family: A; src: url(/f/dejavu-sub.g.woff2) format("woff2"); }
            @font-face { font-family: B; src: url(/f/dejavu-serif-bold-sub.g.woff2); font-weight: 700 }
            span { display: inline-block; font-size: 20px }
          </style><span id=a style="font-family:A,sans-serif">Hamburgefonts</span><br><span id=b style="font-family:B;font-weight:700">Hamburgefonts</span><br><span id=c style="font-family:sans-serif">Hamburgefonts</span>""", base)
        val invalidations = java.util.concurrent.atomic.AtomicInteger(); p.onInvalidate = { invalidations.incrementAndGet() }
        assertEquals(13 * 8.0, width(p, "a"))                 // first layout: fallback
        waitFor("fonts") { p.fontSet.stats.loaded.get() == 2 && !p.fontSet.loading }
        Thread.sleep(150)
        assertEquals(1, invalidations.get(), "both fonts arrived within one batch: one relayout")
        assertTrue(p.dirty)
        val a = measurer.fonts.values.first { it.name(1) == "DejaVu Sans" }
        val expected = "Hamburgefonts".sumOf { a.advanceUnits(it.code) } * 20.0 / a.unitsPerEm
        assertEquals(expected, width(p, "a"), 1e-6)
        assertNotEquals(13 * 8.0, width(p, "b")); assertEquals(13 * 8.0, width(p, "c"))
        assertEquals(1, requests.count { it.endsWith("dejavu-sub.g.woff2") })
        // laid out again with the fonts: nothing changes now, no further relayout
        p.ensureLayout(); assertFalse(p.treeStillCurrent().not())
        Thread.sleep(100); assertEquals(1, invalidations.get())
    }

    @Test fun onlyFacesWithTextInTheirRangeAreDownloaded() {
        val base = server()
        val p = page("""<style>
            @font-face { font-family: U; src: url(/f/dejavu-sub.g.woff2); unicode-range: U+0000-00FF }
            @font-face { font-family: U; src: url(/f/inter-var-latin.woff2); unicode-range: U+0400-04FF }
            @font-face { font-family: U; src: url(/f/dejavu-serif-bold-sub.g.woff2); font-weight: 700; unicode-range: U+0000-00FF }
            @font-face { font-family: Unused; src: url(/f/inter-bold-sub.g.woff2) }
          </style><span id=a style="font-family:U;display:inline-block">Hello</span>""", base)
        width(p, "a")
        waitFor("latin face") { p.fontSet.stats.loaded.get() == 1 }
        Thread.sleep(100)
        assertEquals(listOf("/f/dejavu-sub.g.woff2"), requests.toList())
    }

    @Test fun missingGlyphsFallBackToTheNextFamilyPerCharacter() {
        val base = server()
        val p = page("""<style>@font-face { font-family: L; src: url(/f/dejavu-sub.g.woff2); }</style><span id=a style="font-family:L;display:inline-block">a中b</span>""", base)
        width(p, "a"); waitFor("load") { p.fontSet.stats.loaded.get() == 1 }; Thread.sleep(100)
        val f = measurer.fonts.values.single()
        val expected = (f.advanceUnits('a'.code) + f.advanceUnits('b'.code)) * 16.0 / f.unitsPerEm + 8.0   // the Han character comes from the fallback
        assertEquals(expected, width(p, "a"), 1e-6)
    }

    @Test fun failedSourceFallsBackToTheNextAndFailuresStayOnFallback() {
        val base = server()
        val p = page("""<style>
            @font-face { font-family: F; src: url(/f/missing.woff2) format("woff2"), url(/f/dejavu-sub.g.woff2) format("woff2"); }
            @font-face { font-family: G; src: url(/f/missing2.woff2); }
          </style><span id=a style="font-family:F;display:inline-block">abc</span><span id=b style="font-family:G;display:inline-block">abc</span>""", base)
        width(p, "a"); waitFor("settled") { p.fontSet.stats.loaded.get() == 1 && p.fontSet.stats.failed.get() == 1 }; Thread.sleep(100)
        assertNotEquals(24.0, width(p, "a")); assertEquals(24.0, width(p, "b"))
        assertTrue(logs.any { it.contains("web font G") })
    }

    @Test fun corsIsCheckedForCrossOriginFonts() {
        val open = server(acao = true); val closed = server(acao = false); val home = server()
        val p = page("""<style>
            @font-face { font-family: O; src: url($open/f/dejavu-sub.g.woff2); }
            @font-face { font-family: C; src: url($closed/f/dejavu-sub.g.woff2); }
          </style><span id=a style="font-family:O;display:inline-block">abc</span><span id=b style="font-family:C;display:inline-block">abc</span>""", home)
        width(p, "a"); waitFor("settled") { p.fontSet.stats.loaded.get() == 1 && p.fontSet.stats.failed.get() == 1 }
        assertTrue(logs.any { it.contains("CORS") })
    }

    @Test fun dataUrlFonts() {
        val b64 = java.util.Base64.getEncoder().encodeToString(res("dejavu-sub.g.woff2"))
        val p = page("""<style>@font-face { font-family: D; src: url(data:font/woff2;base64,$b64) format("woff2"); }</style><span id=a style="font-family:D;display:inline-block">abc</span>""", server())
        width(p, "a"); waitFor("load") { p.fontSet.stats.loaded.get() == 1 }; Thread.sleep(100)
        assertNotEquals(24.0, width(p, "a"))
    }

    /** Text that one font draws is measured and drawn in one piece, without splitting it or measuring it again for the next piece's position. */
    @Test fun textInOneFontCostsOnePlatformCallToMeasureAndNoneToDraw() {
        val base = server()
        val p = page("""<style>@font-face { font-family: L; src: url(/f/dejavu-sub.g.woff2); }</style><span id=a style="font-family:L;display:inline-block">Hamburgefonts</span>""", base)
        width(p, "a"); waitFor("load") { p.fontSet.stats.loaded.get() == 1 && !p.fontSet.loading }; Thread.sleep(100)
        val font = FontSpec(listOf("L", "sans-serif"), 16.0, 400, false)
        val before = measurer.widthCalls.get()
        repeat(100) { p.measurer.width("Hamburgefonts", font) }
        assertEquals(100, measurer.widthCalls.get() - before, "one platform call per measure call")
        val drawn = ArrayList<Pair<String, FontSpec>>()
        val rec = object : Gfx by HitGfx(-1.0, -1.0) { override fun drawText(text: String, x: Double, baselineY: Double, font: FontSpec, color: Int, letterSpacing: Double) { drawn.add(text to font) } }
        val g = FontRunGfx(rec, p.fontSet, p.measurer)
        val b2 = measurer.widthCalls.get()
        g.drawText("Hamburgefonts", 0.0, 0.0, font, 0, 0.0)
        assertEquals(b2, measurer.widthCalls.get(), "drawing one piece measures nothing")
        assertEquals(1, drawn.size); assertEquals("Hamburgefonts", drawn[0].first); assertNotEquals(font, drawn[0].second)
        // two fonts in one run (the Han character is not in the face): two pieces drawn, the first one measured for the second one's position, the last one not
        drawn.clear(); val b3 = measurer.widthCalls.get()
        g.drawText("ab中", 0.0, 0.0, font, 0, 0.0)
        assertEquals(listOf("ab", "中"), drawn.map { it.first })
        assertEquals(1, measurer.widthCalls.get() - b3, "only the first piece is measured")
        assertEquals(12.0, p.measurer.ascent(font))
    }

    @Test fun closingThePageUnregistersItsFontsAndFreesIt() {
        val base = server()
        var p: Page? = page("""<style>@font-face { font-family: A; src: url(/f/dejavu-sub.g.woff2); }</style><span id=a style="font-family:A;display:inline-block">abc</span>""", base)
        width(p!!, "a"); waitFor("load") { p!!.fontSet.stats.loaded.get() == 1 }
        assertEquals(1, measurer.fonts.size)
        val ref = java.lang.ref.WeakReference(p); val setRef = java.lang.ref.WeakReference(p.fontSet)
        p.shutdown(); pages.clear()
        assertEquals(0, measurer.fonts.size); assertEquals(1, measurer.unregistered.size)
        p = null
        repeat(10) { System.gc(); if (ref.get() == null && setRef.get() == null) return; Thread.sleep(50) }
        fail("page or font set still reachable after shutdown")
    }
}
