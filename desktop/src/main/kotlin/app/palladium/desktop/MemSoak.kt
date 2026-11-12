package app.palladium.desktop

import app.palladium.engine.browser.Tab
import app.palladium.engine.browser.TabListener
import app.palladium.engine.dom.Element
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.Platform
import app.palladium.engine.paint.PaintOptions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Memory soak: one live tab (layout thread, paint "UI" thread, script actions on the UI thread) that loads a page N times and,
 * after each load, scrolls, taps the elements given and reports the heap in use after a forced GC. Run it under a small -Xmx.
 * Usage: MemSoak <url> [width=1385] [height=830] [loads=5] [settleSec=6] [tapSelectors, ';'-separated, e.g. "sup.reference a;#mw-mf-main-menu-button"] [alternateUrl]
 */
object MemSoak {
    private fun matches(e: Element, s: String): Boolean {
        val m = Regex("([a-zA-Z][a-zA-Z0-9-]*)?((?:[.#][^.#]+)*)").matchEntire(s) ?: return false
        val tag = m.groupValues[1]; var id = ""; val cls = ArrayList<String>()
        for (p in Regex("[.#][^.#]+").findAll(m.groupValues[2])) { if (p.value[0] == '#') id = p.value.drop(1) else cls.add(p.value.drop(1)) }
        return (tag.isEmpty() || e.localName == tag) && (id.isEmpty() || e.getAttribute("id") == id) && cls.all { e.classList.contains(it) }
    }
    private fun find(root: Element, sel: String): Element? {
        val parts = sel.split(' ').filter { it.isNotEmpty() }
        return root.descendants().firstOrNull { e -> matches(e, parts.last()) && (parts.size == 1 || run { var ok = parts.size - 2; var p = e.parent; while (p != null && ok >= 0) { if (p is Element && matches(p, parts[ok])) ok--; p = p.parent }; ok < 0 }) }
    }
    private fun used(): Long { System.gc(); Thread.sleep(150); System.gc(); val rt = Runtime.getRuntime(); return (rt.totalMemory() - rt.freeMemory()) shr 20 }

    @JvmStatic fun main(args: Array<String>) {
        val url = args[0]; val dw = args.getOrNull(1)?.toDouble() ?: 1385.0; val dh = args.getOrNull(2)?.toDouble() ?: 830.0
        val loads = args.getOrNull(3)?.toInt() ?: 5; val settle = args.getOrNull(4)?.toLong() ?: 6L
        val taps = args.getOrNull(5)?.split(';')?.filter { it.isNotBlank() } ?: emptyList(); val alt = args.getOrNull(6)
        val logs = java.util.Collections.synchronizedList(ArrayList<String>())
        val platform = object : Platform by AwtPlatform { override fun log(msg: String) { logs.add(msg) } }
        val ui = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "ui").also { it.isDaemon = true } }
        val layoutExec = Executors.newSingleThreadExecutor { r -> Thread(r, "palladium-layout").also { it.isDaemon = true } }
        val pending = AtomicBoolean(); var loaded = CountDownLatch(1)
        lateinit var tab: Tab
        var scrollY = 0.0
        fun paint() = ui.execute {
            val p = tab.page; val tr = p.tree ?: return@execute
            try { p.paintTree(tr, app.palladium.engine.paint.ContentCountingGfx(app.palladium.engine.paint.HitGfx(-1.0, -1.0)), PaintOptions(0.0, scrollY, p.layoutWidth, dh / p.initialScale)) } catch (e: Throwable) { logs.add("paint failed: $e") }
        }
        tab = Tab(platform, HttpClient(), object : TabListener {
            override fun onInvalidate(tab: Tab) {
                if (!pending.compareAndSet(false, true)) return
                layoutExec.execute { try { val p = tab.page; if (p.dirty || p.tree == null) p.ensureLayout() } catch (e: Throwable) { logs.add("layout failed: $e") }; pending.set(false); paint() }
            }
            override fun onLoadFinished(tab: Tab) { loaded.countDown() }
            override fun onScriptAction(tab: Tab, action: () -> Unit) { ui.execute(action) }
        })
        tab.javascriptEnabled = System.getenv("JS") != "0"; tab.deviceWidth = dw; tab.deviceHeight = dh
        val rt = Runtime.getRuntime()
        println("start: ${used()} MB after GC (max ${rt.maxMemory() shr 20} MB)")
        for (i in 1..loads) {
            val u = if (alt != null && i % 2 == 0) alt else url
            loaded = CountDownLatch(1); logs.clear()
            val t0 = System.currentTimeMillis()
            ui.submit { tab.load(u) }.get()
            val ok = loaded.await(120, TimeUnit.SECONDS); val ms = System.currentTimeMillis() - t0
            Thread.sleep(settle * 1000)
            val peakBefore = (rt.totalMemory() - rt.freeMemory()) shr 20
            // scroll through the first screens
            for (k in 0..6) { scrollY = k * 600.0; paint(); Thread.sleep(150) }
            for (sel in taps) {
                val tr = tab.page.tree ?: continue
                val el = find(tr.doc.documentElement!!, sel) ?: run { println("  no match for '$sel'"); null } ?: continue
                val res = java.util.concurrent.LinkedBlockingQueue<String>()
                ui.submit { tab.click(el, sel) { res.add("handled=$it") } }
                res.poll(10, TimeUnit.SECONDS); Thread.sleep(1500)
            }
            Thread.sleep(2000)
            val tr = tab.page.tree
            println("load $i of $u: ${if (ok) "done" else "TIMEOUT"} in $ms ms; heap before GC $peakBefore MB, after GC ${used()} MB; elements ${tr?.doc?.documentElement?.descendants()?.count()}; errors: ${logs.count { it.contains("OutOfMemory") || it.contains("failed") }}")
            if (System.getenv("SOAK_LOG") == "1") logs.filter { it.startsWith("load:") || it.contains("profile:") || it.contains("scripts:") }.forEach { println("    " + it.take(300)) }
        }
        if (System.getenv("SOAK_PATH") != null) {
            // after one more load, who still holds the previous pages' documents?
            val cur = tab.page.doc
            val path = RefPath.find(listOf("tab" to tab, "logs" to logs), { it is app.palladium.engine.page.Page && it !== tab.page })
            println("path to a stale Document: " + (path?.joinToString("\n  ") ?: "none found"))
        }
        tab.close(); Thread.sleep(500)
        println("after close: ${used()} MB")
        System.getenv("SOAK_HOLD")?.let { Thread.sleep(it.toLong() * 1000) }
        System.exit(0)
    }
}
