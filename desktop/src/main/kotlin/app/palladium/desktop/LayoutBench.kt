package app.palladium.desktop

import app.palladium.engine.css.*
import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.Page

/**
 * Times what one full layout of a loaded page costs, split into style, box building and layout: the price of every layout a
 * script forces. Usage: layoutbench <url|file> [width] [rounds]
 */
object LayoutBench {
    @JvmStatic fun main(args: Array<String>) {
        val src = args[0]; val dw = args.getOrNull(1)?.toDouble() ?: 412.0; val rounds = args.getOrNull(2)?.toInt() ?: 20
        val http = HttpClient(); Snapshot.install(http)
        val page = Page(AwtPlatform, http)
        page.javascriptEnabled = System.getenv("PALLADIUM_JS") != "0"
        page.deviceWidth = dw; page.deviceHeight = 800.0
        if (java.io.File(src).exists()) page.loadHtml(java.io.File(src).readText(), java.io.File(src).toURI().toString()) else page.load(src)
        Snapshot.finish()
        val s0 = AwtPlatform.measurer.stats!!.snapshot(); val t0 = System.nanoTime()
        page.layout()
        System.err.println("page's own first layout %.1f ms: ".format((System.nanoTime() - t0) / 1e6) + AwtPlatform.measurer.stats!!.since(s0))
        val env = page.env(); val doc = page.doc
        val n = (sequenceOf(doc.documentElement!!) + doc.documentElement!!.descendants()).count()
        val main = Thread.currentThread()
        val self = java.util.concurrent.ConcurrentHashMap<String, Int>(); val incl = java.util.concurrent.ConcurrentHashMap<String, Int>()
        val on = java.util.concurrent.atomic.AtomicBoolean(true)
        if (System.getenv("PROFILE") == "1") Thread {
            while (on.get()) {
                val st = main.stackTrace
                st.firstOrNull()?.let { f -> self.merge(st.take(4).joinToString(" < ") { f -> "${f.className.substringAfterLast('.')}.${f.methodName}:${f.lineNumber}" }, 1, Int::plus) }
                val seen = HashSet<String>(); for (f in st) { val k = "${f.className.substringAfterLast('.').substringBefore('$')}.${f.methodName}"; if (seen.add(k)) incl.merge(k, 1, Int::plus) }
                Thread.sleep(2)
            }
        }.also { it.isDaemon = true; it.start() }
        var tStyle = 0L; var tBox = 0L; var tLayout = 0L; var tAll = 0L
        val mx = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val ms = AwtPlatform.measurer.stats!!
        val gcs = java.lang.management.ManagementFactory.getGarbageCollectorMXBeans()
        fun gcCount() = gcs.sumOf { it.collectionCount }
        repeat(rounds) { i ->
            val m0 = ms.snapshot(); val al0 = mx.getThreadAllocatedBytes(main.id); val g0 = gcCount()
            val a = System.nanoTime()
            val se = StyleEngine(env)
            for ((s, m) in page.sheets) se.add(s, 1, m)
            val styles = se.computeTree(doc)
            Pipeline.propagateOverflow(doc, styles)
            val b = System.nanoTime()
            val builder = BoxBuilder(doc, styles, se, page)
            val root = builder.build()
            val c = System.nanoTime()
            val c1 = mx.getThreadAllocatedBytes(main.id)
            val le = LayoutEngine(AwtPlatform.measurer, page, page.layoutWidth, page.layoutHeight); le.layout(root!!)
            val d = System.nanoTime()
            if (i == 0) { var nb = 0; fun cnt(b: Box) { nb++; b.children.forEach { cnt(it) } }; cnt(root); System.err.println("boxes $nb: ${le.counters()}") }
            if (i == 0 || i == rounds - 1) System.err.println("round $i: ${ms.since(m0)}; allocated ${(mx.getThreadAllocatedBytes(main.id) - al0) shr 20} MB (layout ${(mx.getThreadAllocatedBytes(main.id) - c1) shr 20} MB), ${gcCount() - g0} GCs")
            if (i == 0) System.err.println("first round (cold code) %.1f ms = style %.1f + boxes %.1f + layout %.1f".format((d - a) / 1e6, (b - a) / 1e6, (c - b) / 1e6, (d - c) / 1e6))
            if (i >= rounds / 2) { tStyle += b - a; tBox += c - b; tLayout += d - c; tAll += d - a }
        }
        val k = (rounds - rounds / 2) * 1_000_000.0
        System.err.println("elements=$n sheets=${page.sheets.size} rules=${page.sheets.sumOf { it.first.rules.size }}")
        System.err.println("full layout %.1f ms = style %.1f + boxes %.1f + layout %.1f (mean of last ${rounds - rounds / 2})".format(tAll / k, tStyle / k, tBox / k, tLayout / k))
        // the page's own layouts: with nothing style-relevant changed they reuse the last style pass (an image arrived, a text changed)
        repeat(3) { page.layout() }
        var a = System.nanoTime(); repeat(5) { page.layout() }
        System.err.println("page.layout() with styles reused %.1f ms".format((System.nanoTime() - a) / 5e6))
        a = System.nanoTime(); repeat(5) { i -> doc.body!!.setAttribute("data-bench", "$i"); doc.attributeChanged(doc.body!!, "class"); page.layout() }
        System.err.println("page.layout() after a style-relevant change %.1f ms; ${page.layoutStats.summary()}".format((System.nanoTime() - a) / 5e6))
        on.set(false)
        if (self.isNotEmpty()) {
            System.err.println("---- self"); self.entries.sortedByDescending { it.value }.take(45).forEach { System.err.println("%6d %s".format(it.value, it.key)) }
            System.err.println("---- inclusive"); incl.entries.sortedByDescending { it.value }.take(45).forEach { System.err.println("%6d %s".format(it.value, it.key)) }
        }
        page.shutdown(); System.exit(0)
    }
}
