package app.palladium.desktop

import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.Page

/**
 * Lays a page out with the block-layout memo off and on and compares the geometry of every box (position, size, scroll extents),
 * and how long each took. Usage: LayoutDiff <url|file> [width]
 */
object LayoutDiff {
    @JvmStatic fun main(args: Array<String>) {
        val src = args[0]; val dw = args.getOrNull(1)?.toDouble() ?: 412.0
        val page = Page(AwtPlatform, HttpClient())
        page.javascriptEnabled = System.getenv("PALLADIUM_JS") == "1"
        page.deviceWidth = dw; page.deviceHeight = 900.0
        if (java.io.File(src).exists()) page.loadHtml(java.io.File(src).readText(), java.io.File(src).toURI().toString()) else page.load(src)
        page.prefetchCssImages()
        fun geometry(t: RenderTree): List<String> {
            val out = ArrayList<String>()
            fun walk(b: Box) {
                out.add("${b.javaClass.simpleName} ${b.x} ${b.y} ${b.w} ${b.h} ${b.relX} ${b.relY}" + (if (b is BlockBox) " ${b.scrollW} ${b.scrollH} ${b.lines.size}" else ""))
                for (c in b.children) walk(c)
            }
            t.root?.let { walk(it) }
            return out
        }
        fun run(memo: Boolean): Triple<List<String>, Long, Long> {
            LayoutEngine.memoEnabled = memo
            var best = Long.MAX_VALUE; var g: List<String> = emptyList(); var skipped = 0L
            repeat(4) {
                page.dirty = true
                val t0 = System.nanoTime(); val t = page.layout(); val ms = (System.nanoTime() - t0) / 1_000_000
                if (ms < best) best = ms
                g = geometry(t); skipped = t.layout.nMemoSkipped
            }
            return Triple(g, best, skipped)
        }
        run(false)   // warm up
        val (a, ta, _) = run(false); val (b, tb, skipped) = run(true)
        var diffs = 0
        if (a.size != b.size) println("DIFFERENT box counts ${a.size} vs ${b.size}") else for (i in a.indices) if (a[i] != b[i]) { if (diffs++ < 5) println("DIFF #$i:\n  off $a[i]\n  on  ${b[i]}".replace("\$a[i]", a[i])) }
        println("${src.takeLast(40)} @$dw: ${a.size} boxes, ${if (diffs == 0 && a.size == b.size) "identical geometry" else "$diffs DIFFERENCES"}; layout (full page.layout, best of 4) memo off $ta ms, on $tb ms; ${skipped} block layouts skipped in the last")
    }
}
