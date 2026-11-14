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
        val http = HttpClient(); Snapshot.install(http)
        val page = Page(AwtPlatform, http)
        page.javascriptEnabled = System.getenv("PALLADIUM_JS") == "1"
        page.deviceWidth = dw; page.deviceHeight = 900.0
        if (java.io.File(src).exists()) page.loadHtml(java.io.File(src).readText(), java.io.File(src).toURI().toString()) else page.load(src)
        page.prefetchCssImages(); Snapshot.finish()
        fun geometry(t: RenderTree): List<String> {
            val out = ArrayList<String>()
            fun walk(b: Box) {
                out.add("${b.javaClass.simpleName}${(b.node as? app.palladium.engine.dom.Element)?.let { "<${it.localName}.${it.getAttribute("class")?.take(30)}>" } ?: ""} ${b.x} ${b.y} ${b.w} ${b.h} ${b.relX} ${b.relY}" + (if (b is BlockBox) " ${b.scrollW} ${b.scrollH} ${b.lines.size}" else ""))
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
        fun near(x: String, y: String): Boolean {
            if (x == y) return true
            val p = x.split(' '); val q = y.split(' '); if (p.size != q.size) return false
            for (k in p.indices) { if (p[k] == q[k]) continue; val u = p[k].toDoubleOrNull(); val v = q[k].toDoubleOrNull(); if (u == null || v == null || Math.abs(u - v) > 1e-9 * Math.max(1.0, Math.abs(u))) return false }
            return true
        }
        if (System.getenv("VERIFY") != null) {
            // every block layout the memo would skip is done for real, and the subtree compared with what the skip would have left
            fun snap(b: Box, out: ArrayList<String>, root: Boolean = true) { out.add("${b.javaClass.simpleName}${(b.node as? app.palladium.engine.dom.Element)?.let { "<${it.localName}.${it.getAttribute("class")?.take(30)}>" } ?: ""} ${if (root) "-" else b.x} ${if (root) "-" else b.y} ${b.w} ${b.h} ${b.relX} ${b.relY}" + (if (b is BlockBox) " ${b.scrollW} ${b.scrollH} ${b.lines.size}" else "")); b.children.forEach { snap(it, out, false) } }
            var bad = 0; var checked = 0
            LayoutEngine.memoVerify = { box, why, redo ->
                val before = ArrayList<String>(); snap(box, before); redo(); val after = ArrayList<String>(); snap(box, after); checked++
                if (System.getenv("VERIFY_TWICE") != null) { redo(); val again = ArrayList<String>(); snap(box, again); if (again != after) println("NOT IDEMPOTENT: ${after[0]} -> ${again[0]}") }
                if (!(before.size == after.size && before.indices.all { near(before[it], after[it]) }) && bad++ < 8) { println("WRONG SKIP of ${before[0]} ($why)"); var shown = 0; for (i in before.indices) if (before[i] != after.getOrNull(i) && shown++ < (System.getenv("VERIFY_LINES")?.toInt() ?: 2)) println("   #$i kept ${before[i]}\n      real ${after.getOrNull(i)}") }
            }
            for (k in 0 until 2) { page.dirty = true; page.layout() }
            LayoutEngine.memoVerify = null
            println("verified $checked memo skips in two layouts, $bad wrong")
        }
        if (System.getenv("IDEMP") != null) {   // is one more layout of the same page, memo off, a no-op? (a layout that reads what the last one left is not a function of its inputs)
            LayoutEngine.memoEnabled = false
            var prev: List<String>? = null
            for (k in 1..6) { page.dirty = true; val g = geometry(page.layout()); if (prev != null) { val n = g.indices.count { g[it] != prev!![it] }; println("layout $k: $n boxes differ from layout ${k - 1}") }; prev = g }
        }
        run(false)   // warm up
        val (a, ta, _) = run(false); val (b, tb, skipped) = run(true)
        // exact equality, and equality up to 1e-9 px: absolutely positioned boxes are placed from the difference of two document positions, which
        // differs in the last digits with where the page was when they were laid out
        System.getenv("GEO_DUMP_OFF")?.let { f -> java.io.File(f).writeText(a.joinToString("\n")) }
        System.getenv("GEO_DUMP")?.let { f -> java.io.File(f).writeText(b.joinToString("\n")) }   // the last layout with the memo on, for comparing two builds
        var diffs = 0; var exact = 0
        if (a.size != b.size) println("DIFFERENT box counts ${a.size} vs ${b.size}") else for (i in a.indices) if (a[i] != b[i]) { exact++; if (!near(a[i], b[i]) && diffs++ < (System.getenv("DIFFS")?.toInt() ?: 5)) println("DIFF #$i:\n  off ${a[i]}\n  on  ${b[i]}") }
        val verdict = if (a.size != b.size) "DIFFERENT BOX COUNTS" else if (diffs > 0) "$diffs DIFFERENCES" else if (exact == 0) "identical geometry" else "identical geometry up to 1e-9 px ($exact boxes differ in the last digits)"
        println("${src.takeLast(40)} @$dw: ${a.size} boxes, $verdict; layout (full page.layout, best of 4) memo off $ta ms, on $tb ms; ${skipped} block layouts skipped in the last")
    }
}
