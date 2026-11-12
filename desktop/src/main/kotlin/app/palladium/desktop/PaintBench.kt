package app.palladium.desktop

import app.palladium.engine.browser.Tab
import app.palladium.engine.browser.TabListener
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.Platform
import app.palladium.engine.paint.HitGfx
import app.palladium.engine.paint.PaintOptions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Warm cost of what the UI thread does per frame and per touch on a loaded page, engine side only (a Gfx that draws nothing): one paint and
 * one hit test at several scroll positions. Usage: PaintBench <url|file> [width=1385] [height=830] [iterations=300]. env JS=0, PB_PROF=1 (top frames of the hit test)
 */
object PaintBench {
    @JvmStatic fun main(args: Array<String>) {
        val src = args[0]; val dw = args.getOrNull(1)?.toDouble() ?: 1385.0; val dh = args.getOrNull(2)?.toDouble() ?: 830.0; val n = args.getOrNull(3)?.toInt() ?: 300
        val platform = object : Platform by AwtPlatform { override fun log(msg: String) {} }
        val loaded = CountDownLatch(1)
        val tab = Tab(platform, HttpClient(), object : TabListener { override fun onLoadFinished(tab: Tab) { loaded.countDown() }; override fun onScriptAction(tab: Tab, action: () -> Unit) { action() } })
        tab.javascriptEnabled = System.getenv("JS") != "0"; tab.deviceWidth = dw; tab.deviceHeight = dh
        tab.load(if (java.io.File(src).exists()) java.io.File(src).toURI().toString() else src)
        loaded.await(120, TimeUnit.SECONDS); Thread.sleep(4000)
        val p = tab.page; val tr = p.ensureLayout()
        val scale = p.initialScale
        println("page ${p.url} layout ${p.layoutWidth.toInt()} px wide, ${tr.root?.h?.toInt()} px tall, ${tr.boxes.size} boxes")
        for (y in doubleArrayOf(0.0, 800.0, 2400.0, 9000.0)) {
            val opts = PaintOptions(0.0, y, dw / scale, dh / scale, null, true, emptyList(), false, false)
            fun time(label: String, f: () -> Unit) {
                repeat(n / 2) { f() }
                val a = System.nanoTime(); repeat(n) { f() }
                println("  y=${y.toInt()} %-9s %.3f ms".format(label, (System.nanoTime() - a) / 1e6 / n))
            }
            time("paint") { p.paintTree(tr, HitGfx(-1.0, -1.0), opts) }
            time("hit test") { p.hitTestTree(tr, 300.0, 400.0, opts) }
        }
        if (System.getenv("PB_PROF") == "1") {
            val opts = PaintOptions(0.0, 800.0, dw / scale, dh / scale, null, true, emptyList(), false, false)
            val self = HashMap<String, Int>(); val th = Thread.currentThread(); var done = false
            val s = Thread { while (!done) { val st = th.stackTrace; st.firstOrNull { it.className.startsWith("app.palladium") }?.let { self.merge(it.className.substringAfterLast('.') + "." + it.methodName + ":" + it.lineNumber, 1, Int::plus) }; Thread.sleep(1) } }.also { it.isDaemon = true; it.start() }
            repeat(n * 10) { p.hitTestTree(tr, 300.0, 400.0, opts) }
            done = true; s.join()
            self.entries.sortedByDescending { it.value }.take(25).forEach { println("%6d %s".format(it.value, it.key)) }
        }
        tab.close(); System.exit(0)
    }
}
