package app.palladium.desktop

import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.Page

/**
 * How often one full layout lays out each block box, and who asked: a histogram of layouts per box (1, 2, 3-4, 5-8, ... times) by
 * display kind, the boxes laid out most, and the call chains behind the repeats (sampled stacks, method names only, outermost first).
 * Usage: LayoutHist <url|file> [width=1385] [topChains=12]. JS=1 runs the page's scripts first (default: off, so the page is the one the server sent).
 * GEO_OUT=<file> also writes the geometry of every box, one line each, for comparing two builds.
 */
object LayoutHist {
    @JvmStatic fun main(args: Array<String>) {
        val src = args[0]; val dw = args.getOrNull(1)?.toDouble() ?: 1385.0; val topN = args.getOrNull(2)?.toInt() ?: 12
        val http = HttpClient(); Snapshot.install(http)
        val page = Page(AwtPlatform, http)
        page.javascriptEnabled = System.getenv("JS") == "1"
        page.deviceWidth = dw; page.deviceHeight = 900.0
        if (java.io.File(src).exists()) page.loadHtml(java.io.File(src).readText(), java.io.File(src).toURI().toString()) else page.load(src)
        page.prefetchCssImages(); Snapshot.finish()
        page.layout()   // warm: sheets, images, text measures
        val counts = java.util.IdentityHashMap<BlockBox, Int>()
        val chains = HashMap<String, Int>(); val chainBox = HashMap<String, String>()
        val sampleEvery = 1
        LayoutEngine.blockHook = { b ->
            val n = (counts[b] ?: 0) + 1; counts[b] = n
            if (n >= 4 && n % sampleEvery == 0) {
                val st = Thread.currentThread().stackTrace
                val sb = StringBuilder(); var last = ""
                for (i in st.indices.reversed()) {
                    val f = st[i]; if (!f.className.contains("palladium.engine.layout")) continue
                    val name = f.className.substringAfterLast('.').substringBefore('$').removeSuffix("Kt") + "." + f.methodName.substringBefore('$')
                    if (name != last && !name.contains("layoutBlockNow") && !name.endsWith(".layoutBlock")) { sb.append(name).append(" > "); last = name }
                }
                val k = sb.toString(); chains.merge(k, 1, Int::plus); chainBox.putIfAbsent(k, "${b.style.display} ${b.kind}")
            }
        }
        val miss = HashMap<String, IntArray>()
        LayoutEngine.memoMiss = { b, why -> miss.getOrPut(why) { IntArray(1) }[0]++ }
        page.dirty = true
        val t0 = System.nanoTime(); val t = page.layout(); val ms = (System.nanoTime() - t0) / 1_000_000
        LayoutEngine.blockHook = null; LayoutEngine.memoMiss = null
        println("why layouts were not skipped by the memo:"); miss.entries.sortedByDescending { it.value[0] }.take(10).forEach { println("  %6d  %s".format(it.value[0], it.key)) }
        val total = counts.values.sum()
        println("${src.takeLast(50)} @$dw: ${counts.size} block boxes laid out, $total block layouts (${"%.1f".format(total.toDouble() / counts.size)} per box), layout ${ms} ms, ${t.layout.counters()}")
        fun bucket(n: Int) = when { n == 1 -> "1"; n == 2 -> "2"; n <= 4 -> "3-4"; n <= 8 -> "5-8"; n <= 16 -> "9-16"; n <= 32 -> "17-32"; else -> "33+" }
        val order = listOf("1", "2", "3-4", "5-8", "9-16", "17-32", "33+")
        val hist = counts.values.groupingBy { bucket(it) }.eachCount()
        println("layouts per box:  " + order.joinToString("  ") { "$it: ${hist[it] ?: 0}" })
        val byKind = HashMap<String, IntArray>()
        for ((b, n) in counts) { val k = "${b.style.display}/${b.kind}"; val a = byKind.getOrPut(k) { IntArray(3) }; a[0]++; a[1] += n; if (n > 8) a[2]++ }
        println("by display/kind (boxes, layouts, boxes laid out more than 8 times):")
        byKind.entries.sortedByDescending { it.value[1] }.take(10).forEach { println("  %-28s %6d %8d %6d".format(it.key, it.value[0], it.value[1], it.value[2])) }
        fun depth(b: Box): Int { var d = 0; var p = b.parent; while (p != null) { d++; p = p.parent }; return d }
        println("most laid out:")
        counts.entries.sortedByDescending { it.value }.take(8).forEach { (b, n) -> println("  %6d x  depth %2d  %s %s <%s class=%s> %.0fx%.0f".format(n, depth(b), b.style.display, b.kind, b.element?.localName, b.element?.getAttribute("class")?.take(40), b.w, b.h)) }
        println("call chains of boxes laid out 4+ times (layouts from the 4th on, outermost first):")
        chains.entries.sortedByDescending { it.value }.take(topN).forEach { println("  %7d  [%s] %s".format(it.value, chainBox[it.key], it.key.removeSuffix(" > ").takeLast(230))) }
        System.getenv("GEO_OUT")?.let { f ->
            val out = StringBuilder()
            fun walk(b: Box) { out.append("${b.javaClass.simpleName} ${b.x} ${b.y} ${b.w} ${b.h} ${b.relX} ${b.relY}").append(if (b is BlockBox) " ${b.scrollW} ${b.scrollH} ${b.lines.size}" else "").append('\n'); for (c in b.children) walk(c) }
            t.root?.let { walk(it) }; java.io.File(f).writeText(out.toString())
        }
        page.shutdown(); System.exit(0)
    }
}
