package app.palladium.engine

import app.palladium.engine.browser.Tab
import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import org.junit.jupiter.api.Timeout
import kotlin.test.*

/**
 * The memory guard reacts on its own thread and early: over 80% of the heap, or at the first blocking collection of a struggling runtime,
 * caches are dropped and the heap collected, without waiting for the next page's first layout (the tablet: 16 s of blocking GCs first).
 */
@Timeout(60)
class MemoryWatchTest {
    private val logs = java.util.concurrent.CopyOnWriteArrayList<String>()
    private var onTrim: () -> Unit = {}
    private val platform = object : Platform {
        override val measurer = object : TextMeasurer {
            override fun width(text: String, font: FontSpec): Double = text.length * 8.0
            override fun ascent(font: FontSpec) = 12.0
            override fun descent(font: FontSpec) = 4.0
            override fun trim() = onTrim()
        }
        override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? = null
        override fun log(msg: String) { logs.add(msg) }
    }
    private var tab: Tab? = null
    @BeforeTest fun start() {
        Memory.resetForTests(); Memory.watchPaused = true
        val f = java.io.File.createTempFile("watch", ".html").also { it.writeText("<!doctype html><body><p>hello</p><script>setInterval(function(){}, 50)</script>"); it.deleteOnExit() }
        tab = Tab(platform, HttpClient()).also { it.javascriptEnabled = true; it.load(f.toURI().toString()) }
        val end = System.currentTimeMillis() + 15_000
        while (tab!!.loading && System.currentTimeMillis() < end) Thread.sleep(10)
        logs.clear()
    }
    @AfterTest fun stop() { tab?.close(); Memory.resetForTests(); Profiler.gcStats = { null } }

    @Test fun overEightyPercentDropsCachesWithoutAnyLayout() {
        Memory.maxOverrideMb = 512; Memory.usedOverrideMb = 420   // 82%: over the soft limit, under the stop limit
        assertTrue(Memory.watchOnce())
        assertTrue(logs.any {
            it.startsWith("memory: heap 420/512 MB (heap over 80%), caches dropped, now heap 420/512 MB") &&
                Regex("\\(cache drop \\d+ ms, GC \\d+ ms, watcher\\)$").containsMatchIn(it)
        }, logs.toString())
        assertTrue(tab!!.scriptsBusy, "the page's scripts must go on below 85%")
    }

    @Test fun aRuntimeCollectionDuringCacheDropAvoidsAnotherGc() {
        var runtimeCollections = 1L
        Profiler.gcStats = { longArrayOf(runtimeCollections, runtimeCollections * 40, 0, 0) }
        Memory.maxOverrideMb = 512
        Memory.usedOverrideMb = 420
        onTrim = {
            runtimeCollections++
            Memory.usedOverrideMb = 100
        }
        val explicitGcs = Memory.explicitGcs
        assertTrue(Memory.watchOnce())
        assertEquals(explicitGcs, Memory.explicitGcs)
        assertTrue(logs.any {
            it.contains("now heap 100/512 MB") &&
                it.endsWith("GC skipped, heap recovered, watcher, runtime GC 1/40 ms, blocking GC 0/0 ms)")
        }, logs.toString())
        assertTrue(tab!!.scriptsBusy)

        onTrim = {}
        Memory.usedOverrideMb = 480
        assertTrue(Memory.watchOnce(), "a cache-only relief cannot delay a new critical relief")
        assertEquals(explicitGcs + 1, Memory.explicitGcs)
        assertFalse(tab!!.scriptsBusy)
    }

    @Test fun belowTheSoftLimitNothingHappens() {
        Memory.maxOverrideMb = 512; Memory.usedOverrideMb = 300
        assertFalse(Memory.watchOnce())
        assertTrue(logs.isEmpty(), logs.toString())
    }

    @Test fun stillFullAfterTheDropStopsTheScripts() {
        Memory.maxOverrideMb = 512; Memory.usedOverrideMb = 480
        assertTrue(Memory.watchOnce())
        assertTrue(logs.any { it.contains("this page's scripts are stopped") }, logs.toString())
        assertFalse(tab!!.scriptsBusy)
    }

    @Test fun theFirstBlockingCollectionOfAStrugglingRuntimeStartsARelief() {
        var blocking = 0L
        Profiler.gcStats = { longArrayOf(10, 100, blocking, blocking * 300) }
        Memory.maxOverrideMb = 512; Memory.usedOverrideMb = 380   // 74%: over the blocking-GC floor, under the soft limit
        assertFalse(Memory.watchOnce(), "the first look only takes the baseline")
        assertFalse(Memory.watchOnce(), "no blocking collection since")
        blocking = 1
        assertTrue(Memory.watchOnce())
        assertTrue(logs.any { it.contains("a blocking GC at 380 MB") && it.contains("caches dropped") }, logs.toString())
        Memory.usedOverrideMb = 300   // a blocking collection at 59% is not pressure: nothing is thrown away for it
        blocking = 2
        assertFalse(Memory.watchOnce())
    }

    @Test fun aLayoutAboveTheSoftLimitRelievesToo() {
        Memory.maxOverrideMb = 512; Memory.usedOverrideMb = 430
        Memory.check(tab!!.page)
        assertTrue(logs.any { it.startsWith("memory: heap 430/512 MB") && it.endsWith(", layout)") }, logs.toString())
    }

    @Test fun theWatcherThreadDoesItsOwnLooking() {
        Memory.watchPaused = false
        Memory.maxOverrideMb = 512; Memory.usedOverrideMb = 420
        val end = System.currentTimeMillis() + 5_000
        while (logs.none { it.contains("caches dropped") } && System.currentTimeMillis() < end) Thread.sleep(20)
        assertTrue(logs.any { it.contains("heap over 80%") && it.contains("caches dropped") }, logs.toString())
    }
}
