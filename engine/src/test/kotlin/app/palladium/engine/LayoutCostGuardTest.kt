package app.palladium.engine

import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

/**
 * Cost guards that count things instead of timing them (wall-clock tests are noise on a shared machine, and the device that matters,
 * a tablet's ART, is not this JVM): measure calls per layout, the web-font wrappers' cost on pages without web fonts, and the kinds of
 * reference objects the engine may create (ART's garbage collector pays for every weak reference, finalizer and cleaner on every cycle).
 * A failure here is not necessarily a bug: it says a cost that was settled has moved, and the NOTES should say why it is worth it.
 */
class LayoutCostGuardTest {
    /** A platform measurer like the app's: a [MeasureCache] over a (here: fake) measure call; [entered] counts calls that reach it from layout. */
    private class CountingMeasurer : TextMeasurer {
        val cache = MeasureCache({ t, f -> t.length * f.size * 0.5 }, { _ -> doubleArrayOf(12.0, 4.0) })
        val entered = AtomicInteger(); @Volatile var lastFont: FontSpec? = null
        override fun width(text: String, font: FontSpec): Double { entered.incrementAndGet(); lastFont = font; return cache.width(text, font) }
        override fun ascent(font: FontSpec) = cache.metrics(font)[0]
        override fun descent(font: FontSpec) = cache.metrics(font)[1]
        override val stats get() = cache.stats
    }

    private val measurer = CountingMeasurer()
    private val platform = object : Platform {
        override val measurer: TextMeasurer = this@LayoutCostGuardTest.measurer
        override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? = null
        override fun log(msg: String) {}
    }

    private val vocabulary = (1..40).map { "word${"x".repeat(it % 7)}$it" }
    private fun article(paragraphs: Int, wordsEach: Int): String = buildString {
        append("<!doctype html><body style='margin:0;font:16px serif'>")
        for (p in 0 until paragraphs) {
            append("<p>"); for (w in 0 until wordsEach) { if (w % 9 == 0) append("<b>"); append(vocabulary[(p * 7 + w * 3) % vocabulary.size]); if (w % 9 == 8) append("</b>"); append(' ') }; append("</p>")
        }
    }

    @Test fun aPageWithoutWebFontsAsksThePlatformOncePerDistinctWordAndFont() {
        val p = Page(platform, HttpClient())
        try {
            p.loadHtml(article(300, 25), "https://example.test/")
            val t = p.ensureLayout(); assertNotNull(t)
            assertFalse(p.fontSet.active, "no @font-face on the page: the wrappers must stay out of the way")
            val platformCalls = measurer.cache.stats.calls
            // 40 words in two fonts (regular and bold), plus separators: a few hundred at most. 8000+ would mean the cache is bypassed
            assertTrue(platformCalls in 1..400, "platform measure calls for one layout: $platformCalls")
            assertTrue(measurer.entered.get() > 5000, "layout asks for each word many times (${measurer.entered.get()}): the cache is what makes that cheap")

            // a second full layout of the same document measures nothing new
            val before = measurer.cache.stats.calls; val askedBefore = measurer.entered.get()
            p.layout()
            assertEquals(before, measurer.cache.stats.calls, "a second layout reached the platform measurer again")
            val askedAgain = measurer.entered.get() - askedBefore
            assertTrue(askedAgain <= askedBefore * 3 / 2 + 100, "a second layout asked for widths $askedAgain times, the first one $askedBefore")
            assertEquals(0, p.fontSet.stats.requests.get())
        } finally { p.shutdown() }
    }

    @Test fun theWebFontWrapperPassesEveryWidthCallStraightThroughWhenNoFaceIsDeclared() {
        val p = Page(platform, HttpClient())
        try {
            p.loadHtml("<!doctype html><body><p>hi</p>", "https://example.test/")
            p.ensureLayout()
            val font = FontSpec(listOf("serif"), 16.0, 400, false)
            val before = measurer.entered.get()
            repeat(1000) { p.measurer.width("some text", font) }
            assertEquals(1000, measurer.entered.get() - before, "one platform call per measure call, no run splitting")
            assertSame(font, measurer.lastFont, "the spec reaches the platform as it is (a copy per call is garbage per call)")
            assertEquals(12.0, p.measurer.ascent(font)); assertEquals(4.0, p.measurer.descent(font))
        } finally { p.shutdown() }
    }

    @Test fun styleAndBoxWorkOnAPageWithoutWebFontsStaysProportionalToItsSize() {
        // blocks and lines laid out per element: a ratio that moved by a factor would be a layout that does work twice (the ratio is deterministic)
        val p = Page(platform, HttpClient())
        try {
            p.loadHtml(article(300, 25), "https://example.test/")
            p.ensureLayout()
            val st = p.layoutStats
            assertTrue(st.layouts in 1..2, "layouts for a static page: ${st.layouts}")
            assertTrue(st.blocks in 300..1200, "block layouts for 300 paragraphs: ${st.blocks}")
            assertTrue(st.lines in 300..4000, "lines for 300 paragraphs: ${st.lines}")
        } finally { p.shutdown() }
    }

    /** Where the engine uses weak references and maps: every one is an object ART's collector has to process in every cycle, so the number may only go down unnoticed. */
    private val weakSites = mapOf(
        "js/CollectionBuiltins.kt" to 3, "js/dom/ElementApis.kt" to 5, "js/dom/Events.kt" to 1, "js/dom/ShadowApis.kt" to 2, "js/dom/Traversal.kt" to 3,
        "page/ImageWatcher.kt" to 2, "page/Memory.kt" to 2, "page/Profiler.kt" to 3, "page/SheetWatcher.kt" to 2,
    )

    @Test fun theEngineCreatesNoFinalizersCleanersSoftOrPhantomReferencesAndNoNewWeakOnes() {
        val root = listOf(File("src/main/kotlin/app/palladium/engine"), File("engine/src/main/kotlin/app/palladium/engine")).firstOrNull { it.isDirectory }
        if (root == null) { println("source tree not found from ${File(".").absolutePath}: skipped"); return }
        val banned = Regex("""\bfinalize\s*\(|\bCleaner\b|\bPhantomReference\b|\bSoftReference\b|\bReferenceQueue\b""")
        val weak = Regex("""\bWeakHashMap\b|\bWeakReference\b""")
        val problems = ArrayList<String>()
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { f ->
            val rel = f.relativeTo(root).invariantSeparatorsPath
            var nWeak = 0
            for ((i, raw) in f.readLines().withIndex()) {
                val line = raw.trim()
                if (line.startsWith("//") || line.startsWith("*") || line.startsWith("/*")) continue
                val code = raw.substringBefore("//")
                if (banned.containsMatchIn(code)) problems.add("$rel:${i + 1} uses a finalizer, cleaner, soft or phantom reference or reference queue: $line")
                if (weak.containsMatchIn(code)) nWeak++
            }
            val allowed = weakSites[rel] ?: 0
            if (nWeak > allowed) problems.add("$rel has $nWeak weak references/maps, $allowed are accounted for (see NOTES-memory.md, 'Layout regression check')")
        }
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }

    @Test fun theSharedInternTableStaysBounded() {
        Intern.clear()
        for (i in 0 until 100_000) Intern.of("name-$i")
        assertTrue(Intern.size <= 30_000, "interned strings: ${Intern.size}")
        assertSame(Intern.of("name-1"), Intern.of(String("name-1".toCharArray())))
        Intern.clear()
    }

    @Test fun theCpuProbeDoesTheSameWorkEveryTimeAndShowsInALoadReport() {
        val a = Profiler.cpuProbeMs(); val b = Profiler.cpuProbeMs()
        assertTrue(a > 0 && b > 0)
        try {
            Profiler.enabled = true
            Profiler.deviceState = { "power save off" }
            val s = Profiler.begin("load of test")
            assertNotNull(s)
            val lines = Profiler.end(s, 0)
            val header = lines.firstOrNull { it.startsWith("profile: load of test") }
            assertNotNull(header, lines.toString())
            assertTrue(Regex("load #\\d+ of this process, cpu probe \\d+ ms before and \\d+ ms after").containsMatchIn(header), header)
            assertTrue(header.endsWith("power save off"), header)
        } finally { Profiler.enabled = false; Profiler.deviceState = { "" } }
    }
}
