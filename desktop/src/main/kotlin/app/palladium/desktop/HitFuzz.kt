package app.palladium.desktop

import app.palladium.engine.browser.Tab
import app.palladium.engine.browser.TabListener
import app.palladium.engine.dom.Element
import app.palladium.engine.layout.RenderTree
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.Platform
import app.palladium.engine.paint.PaintOptions
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Hit-test fuzz as PageView does it (Page.hitTestTree on the view's tree, device px / scale): a grid over the first screens, the centre of
 * every element's box and points outside the document, at several scales, while the page loads (layouts and images arriving) and after.
 * Usage: HitFuzz <url> [width=800] [seconds=12]   (env JS=0 turns scripts off). Prints every distinct exception with its top frames.
 */
object HitFuzz {
    @JvmStatic fun main(args: Array<String>) {
        val url = args.getOrNull(0) ?: "https://en.wikipedia.org/wiki/Cat"
        val dw = args.getOrNull(1)?.toDouble() ?: 800.0
        val secs = args.getOrNull(2)?.toLong() ?: 12L
        val platform = object : Platform by AwtPlatform { override fun log(msg: String) {} }
        val loaded = CountDownLatch(1)
        var tree: RenderTree? = null
                val tab = Tab(platform, HttpClient(), object : TabListener {
            override fun onLoadFinished(tab: Tab) { loaded.countDown() }
            override fun onScriptAction(tab: Tab, action: () -> Unit) { action() }
        })
        tab.javascriptEnabled = System.getenv("JS") != "0"; tab.deviceWidth = dw; tab.deviceHeight = 800.0
        val failures = java.util.concurrent.ConcurrentHashMap<String, Int>()
        val tests = java.util.concurrent.atomic.AtomicLong()
        val scales = doubleArrayOf(1.0, 1.01, 2.0, 0.5)
        fun hit(tr: RenderTree, dx: Double, dy: Double, zoom: Double, scrollY: Double, scrollX: Double = 0.0) {
            val scale = tab.page.initialScale * zoom
            val opts = PaintOptions(scrollX, scrollY, dw / scale, 800.0 / scale, tab.focused, true, emptyList(), false, false)
            tests.incrementAndGet()
            try { tab.page.hitTestTree(tr, dx / scale, dy / scale, opts) } catch (e: Throwable) {
                failures.merge(e.javaClass.simpleName + " " + e.stackTrace.take(6).joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}(${it.fileName}:${it.lineNumber})" }, 1, Int::plus)
            }
        }
        val rnd = Random(7)
        fun sweep(tr: RenderTree) {
            val h = maxOf(tr.root?.let { maxOf(it.scrollH, it.h) } ?: 0.0, 1000.0)
            for (zoom in scales) {
                val scale = tab.page.initialScale * zoom
                for (sy in doubleArrayOf(0.0, 800.0, 2400.0, h / 2, maxOf(0.0, h - 800.0 / scale), h + 500)) {
                    for (i in 0 until 40) hit(tr, rnd.nextDouble() * dw, rnd.nextDouble() * 800.0, zoom, sy)
                    for (p in doubleArrayOf(-5.0, 0.0, dw - 1, dw, dw + 300)) for (q in doubleArrayOf(-5.0, 0.0, 799.0, 800.0, 1200.0)) hit(tr, p, q, zoom, sy)
                    hit(tr, Double.NaN, 3.0, zoom, sy); hit(tr, 1e9, -1e9, zoom, sy)
                    hit(tr, 10.0, 10.0, zoom, sy, 5000.0)
                }
            }
        }
        // phase 1: a thread hits the view's newest tree continuously while the page loads and images arrive
        val stop = java.util.concurrent.atomic.AtomicBoolean()
        val layouter = Thread { while (!stop.get()) { try { tree = tab.page.ensureLayout() } catch (e: Throwable) { failures.merge("layout " + e, 1, Int::plus) }; Thread.sleep(30) } }.also { it.isDaemon = true }
        val hitter = Thread { var n = 0; while (!stop.get()) { val tr = tree; if (tr != null) { sweepSome(tr, rnd, ::hit, scales); n++ }; Thread.sleep(5) } }.also { it.isDaemon = true }
        tab.load(url)
        layouter.start(); hitter.start()
        loaded.await(60, TimeUnit.SECONDS); Thread.sleep(secs * 1000)
        stop.set(true); layouter.join(5000); hitter.join(5000)
        println("during load + $secs s: ${tests.get()} hit tests, ${failures.size} distinct failures")
        // phase 2: the settled page
        val tr = tab.page.ensureLayout(); tree = tr
        val before = tests.get()
        sweep(tr)
        // the centre of every element's box, at each scale, scrolled to it
        var els = 0
        for (e in tr.doc.documentElement!!.descendants()) {
            val b = tr.boxes[e] ?: continue
            val (x, y) = tr.layout.docPos(b)
            for (zoom in scales) { val sc = tab.page.initialScale * zoom; hit(tr, ((x + b.w / 2) * sc - 0.0).coerceIn(-50.0, dw + 50), 400.0, zoom, maxOf(0.0, y - 400.0 / sc)); els++ }
        }
        println("settled: ${tests.get() - before} hit tests ($els over element centres), page ${tr.root?.h?.toInt()} px tall")
        println("TOTAL ${tests.get()} hit tests, ${failures.size} distinct failures")
        for ((k, v) in failures) println("  x$v $k")
        tab.close(); System.exit(if (failures.isEmpty()) 0 else 1)
    }
    private fun sweepSome(tr: RenderTree, rnd: Random, hit: (RenderTree, Double, Double, Double, Double, Double) -> Unit, scales: DoubleArray) {
        val h = maxOf(tr.root?.let { maxOf(it.scrollH, it.h) } ?: 0.0, 1000.0)
        for (i in 0 until 60) hit(tr, rnd.nextDouble() * 800.0, rnd.nextDouble() * 800.0, scales[rnd.nextInt(scales.size)], rnd.nextDouble() * h, 0.0)
    }
}
