package app.palladium.desktop

import app.palladium.engine.browser.Tab
import app.palladium.engine.browser.TabListener
import app.palladium.engine.dom.Element
import app.palladium.engine.dom.Node
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.Platform
import app.palladium.engine.paint.PaintOptions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The hit test that paints everything into the hit Gfx (`full = true`, the old way) against the fast one (`hitOnly`), point by point: a grid
 * over several scroll positions and zooms plus the centre of every element's box. Usage: HitCompare <url|file> [width=1385] [height=830]. env JS=0
 */
object HitCompare {
    private fun d(n: Node?): String { val e = n as? Element ?: n?.parent as? Element; return if (n == null) "null" else (if (n is Element) "" else "text in ") + (e?.let { "<${it.localName}${it.getAttribute("class")?.let { c -> "." + c.take(30) } ?: ""}>" } ?: "?") }
    @JvmStatic fun main(args: Array<String>) {
        val src = args[0]; val dw = args.getOrNull(1)?.toDouble() ?: 1385.0; val dh = args.getOrNull(2)?.toDouble() ?: 830.0
        val platform = object : Platform by AwtPlatform { override fun log(msg: String) {} }
        val loaded = CountDownLatch(1)
        val tab = Tab(platform, HttpClient(), object : TabListener { override fun onLoadFinished(tab: Tab) { loaded.countDown() }; override fun onScriptAction(tab: Tab, action: () -> Unit) { action() } })
        tab.javascriptEnabled = System.getenv("JS") != "0"; tab.deviceWidth = dw; tab.deviceHeight = dh
        tab.load(if (java.io.File(src).exists()) java.io.File(src).toURI().toString() else src)
        loaded.await(120, TimeUnit.SECONDS); Thread.sleep(4000)
        val p = tab.page; val tr = p.ensureLayout()
        val page = tr.root?.let { maxOf(it.scrollH, it.h) } ?: 0.0
        var n = 0L; var bad = 0; var nonNull = 0L
        val seen = HashSet<String>()
        fun cmp(x: Double, y: Double, zoom: Double, sy: Double, sx: Double, why: String) {
            val scale = p.initialScale * zoom
            val opts = PaintOptions(sx, sy, dw / scale, dh / scale, null, true, emptyList(), false, false)
            val a = p.hitTestTree(tr, x / scale, y / scale, opts, full = true)
            val b = p.hitTestTree(tr, x / scale, y / scale, opts)
            n++; if (a != null) nonNull++
            if (a !== b) { bad++; if (seen.add(d(a) + " vs " + d(b)) && seen.size <= 40) println("MISMATCH ($why) at device ($x,$y) zoom $zoom scrollY=${sy.toInt()}: full=${d(a)} fast=${d(b)}") }
        }
        val ys = (listOf(0.0, 400.0, 2400.0, page / 2, page - dh, page + 100) + (1..12).map { it * page / 13 }).filter { it >= 0 }
        for (zoom in doubleArrayOf(1.0, 2.0, 0.6)) for (sy in ys) {
            var yy = 3.0; while (yy < dh) { var xx = 5.0; while (xx < dw) { cmp(xx, yy, zoom, sy, 0.0, "grid"); xx += 67.0 }; yy += 41.0 }
        }
        // the centre of every element's box, scrolled so that it is in view
        var els = 0
        for (e in tr.doc.documentElement!!.descendants()) {
            val b = tr.boxes[e] ?: continue
            val (x, y) = tr.layout.docPos(b)
            cmp((x + b.w / 2).coerceIn(0.0, dw - 1) * p.initialScale, 300.0, 1.0, maxOf(0.0, y + minOf(b.h, 60.0) / 2 - 300.0 / p.initialScale), 0.0, "centre"); els++
            if (els > 4000) break
        }
        println("${p.url}: $n comparisons (${nonNull} with a hit), $bad mismatches, ${seen.size} distinct, page ${page.toInt()} px tall, ${tr.boxes.size} boxes")
        tab.close(); System.exit(if (bad == 0) 0 else 1)
    }
}
