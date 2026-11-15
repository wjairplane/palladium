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
 *
 * Multi-site mode: SOAK_SITES="url1 url2 ..." (space-separated; `data:big` is a 16000 px tall data: page, `about:home` as the tab loads it)
 * visits the sites in turn in ONE tab (a different site each load, `loads` counts the whole cycles) and prints the heap after GC for every
 * step. SOAK_FRESH=1 closes the tab and opens a new one for every page (the control: what each page costs when nothing carries over),
 * SOAK_BACK=1 also goes Back/Forward once between sites.
 * Dwell and navigation switches: SOAK_DWELL=<sec> keeps every site whose URL contains SOAK_DWELL_MATCH (default "nytimes") open that long after
 * its settle time, scrolling (a paint) every 2 s; each minute prints the live set after GC (and RetainSizes at depth SOAK_SIZES_AT_DWELL, a
 * class histogram with SOAK_HISTO=1). SOAK_BUSY=<ms> runs a busy-loop script of that many ms on the page being left, 0.8 s before
 * navigating away (a long task at navigation time). SOAK_DURING=1 prints the live set before each navigation starts and, after a forced
 * GC, 0.3 s, 1.5 s and 4 s into the next load. The first argument is then ignored (pass anything).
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
    private fun bigDataPage(): String = "data:text/html," + java.net.URLEncoder.encode("<!doctype html><title>source</title><pre style='font:12px monospace'>" + (1..700).joinToString("\n") { "line $it: <div class=\"row\"><a href=\"/x$it\">link number $it with some text to wrap</a></div>".replace("<", "&lt;") } + "</pre>", "UTF-8").replace("+", "%20")
    /** SOAK_DROP=1: the shared caches (compiled scripts, text pieces, SVG) are emptied before each measurement: what is left is the page and anything leaked. */
    private fun used(): Long { if (System.getenv("SOAK_DROP") == "1") app.palladium.engine.page.Memory.dropShared(); System.gc(); Thread.sleep(150); System.gc(); val rt = Runtime.getRuntime(); return (rt.totalMemory() - rt.freeMemory()) shr 20 }

    /** Sizes of the script runner's queues (reflection; the page's heap is mostly script state, so what piles up shows here). */
    private fun runnerCounts(p: app.palladium.engine.page.Page): String = try {
        val sr = p.javaClass.getDeclaredField("scripts").also { it.isAccessible = true }.get(p) ?: return "no scripts"
        fun f(n: String) = sr.javaClass.getDeclaredField(n).also { it.isAccessible = true }.get(sr)
        "timers ${(f("timers") as Collection<*>).size}, pending ids ${(f("pending") as Collection<*>).size}, frames ${(f("frames") as Collection<*>).size}, held ${(f("held") as Collection<*>).size}, soon ${(f("soon") as Collection<*>).size}, dynQueue ${(f("dynQueue") as Collection<*>).size}"
    } catch (e: Throwable) { "counts: $e" }

    private fun ctorName(o: app.palladium.engine.js.JSObject) = ((o.proto?.ownProp("constructor")?.value as? app.palladium.engine.js.JSObject)?.ownProp("name")?.value as? String)
    private fun brief(v: Any?): String = when (v) {
        is String -> "\"" + v.take(60) + "\""
        is app.palladium.engine.js.JSArray -> "Array(${v.length})"
        is app.palladium.engine.js.Closure -> "fn " + v.code.name
        is app.palladium.engine.js.JSObject -> (ctorName(v) ?: v.className)
        else -> v.toString().take(40)
    }
    /** SOAK_JSFIND=<constructor name>: the first script object built by that constructor (and the path to it): its keys and values, and the constructor's source. */
    private fun jsFind(p: app.palladium.engine.page.Page, name: String) {
        var hit: app.palladium.engine.js.JSObject? = null
        // "Name:detached": only objects whose stateNode is a DOM node that is no longer in the document
        val ctor = name.substringBefore(':'); val detached = name.endsWith(":detached")
        fun detachedNode(o: app.palladium.engine.js.JSObject): Boolean {
            val sn = o.ownProp("stateNode")?.value ?: return false
            val f = try { sn.javaClass.getDeclaredField("node").also { it.isAccessible = true }.get(sn) } catch (e: Throwable) { return false }
            return f is app.palladium.engine.dom.Element && !f.isConnected
        }
        val path = RefPath.find(listOf("page" to p), { it is app.palladium.engine.js.JSObject && ctorName(it) == ctor && (!detached || detachedNode(it)) && run { hit = it; true } }, limit = 60_000_000, skipVia = (System.getenv("SOAK_SKIP") ?: "").split(',').filter { it.isNotBlank() }.toSet())
        println("  jsfind $name: " + (path?.takeLast(30)?.joinToString("\n    ") ?: "none"))
        val h = hit ?: return
        val d = h.dict
        val keys: List<Any> = if (d != null) d.keys.toList() else (0 until h.shape.count).map { h.shape.keys[it]!! }
        println("  keys: " + keys.take(30).joinToString(", ") { k -> "$k=" + brief(h.ownProp(k)?.value) })
        (h.proto?.ownProp("constructor")?.value as? app.palladium.engine.js.Closure)?.let { println("  ctor source: " + it.code.source.take(500).replace("\n", " ")) }
        val pr = h.proto
        if (pr != null) println("  proto keys: " + ((0 until pr.shape.count).map { pr.shape.keys[it].toString() } + (pr.dict?.keys?.map { it.toString() } ?: emptyList())).take(40).joinToString(", "))
    }

    /** SOAK_EXPERIMENT=1: what do the module tables hold by themselves? Clears them by reflection (the page is not usable afterwards) and prints the live set between steps. */
    private fun experiment(p: app.palladium.engine.page.Page, used: () -> Long) {
        val sr = p.javaClass.getDeclaredField("scripts").also { it.isAccessible = true }.get(p) ?: return
        fun field(o: Any, n: String): Any? { var k: Class<*>? = o.javaClass; while (k != null) { try { return k.getDeclaredField(n).also { it.isAccessible = true }.get(o) } catch (e: NoSuchFieldException) { k = k.superclass } }; return null }
        println("  experiment: live ${used()} MB at start")
        p.http.cache.dropMemory(); println("  experiment: after dropping the HTTP cache's memory copies: live ${used()} MB")
        app.palladium.engine.js.CompiledScripts.clear(); println("  experiment: after clearing the compiled-script cache: live ${used()} MB")
        app.palladium.engine.layout.TextUtil.clearCache(); println("  experiment: after clearing the text-piece cache: live ${used()} MB")
        (field(sr, "modFetches") as? MutableMap<*, *>)?.let { println("    modFetches entries ${it.size}"); it.clear() }
        println("  experiment: after clearing modFetches: live ${used()} MB")
        val realm = field(sr, "realm") ?: return
        val ms = field(realm, "modules"); val map = ms?.let { field(it, "map") } as? Map<*, *>
        var n = 0
        map?.values?.forEach { rec -> if (rec != null) { try { val f = rec.javaClass.getDeclaredField("code"); f.isAccessible = true; f.set(rec, null); n++ } catch (e: Throwable) { println("    cannot clear: $e"); return } } }
        println("  experiment: after dropping the top-level code of $n module records: live ${used()} MB")
    }

    @JvmStatic fun main(args: Array<String>) {
        if (System.getenv("SOAK_FONTS") == "0") app.palladium.engine.page.Page.webFontsDefault = false   // the control: no web fonts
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
        val sites = System.getenv("SOAK_SITES")?.split(' ')?.filter { it.isNotBlank() }?.map { if (it == "data:big") bigDataPage() else it }
        fun paint() = ui.execute {
            val p = tab.page; val tr = p.tree ?: return@execute
            try { p.paintTree(tr, app.palladium.engine.paint.ContentCountingGfx(app.palladium.engine.paint.HitGfx(-1.0, -1.0)), PaintOptions(0.0, scrollY, p.layoutWidth, dh / p.initialScale)) } catch (e: Throwable) { logs.add("paint failed: $e") }
        }
        val http = HttpClient()
        System.getenv("SOAK_SNAPS")?.let { Snapshot.installMulti(http, it.split(':').filter { d -> d.isNotBlank() }.map { d -> java.io.File(d) }) }
        fun newTab(): Tab = Tab(platform, http, object : TabListener {
            override fun onInvalidate(tab: Tab) {
                if (!pending.compareAndSet(false, true)) return
                layoutExec.execute { try { val p = tab.page; if (p.dirty || p.tree == null) p.ensureLayout() } catch (e: Throwable) { logs.add("layout failed: $e") }; pending.set(false); paint() }
            }
            override fun onLoadFinished(tab: Tab) { loaded.countDown() }
            override fun onLoadFailed(tab: Tab, url: String, error: String) { loaded.countDown() }
            override fun onScriptAction(tab: Tab, action: () -> Unit) { ui.execute(action) }
        }).also { it.javascriptEnabled = System.getenv("JS") != "0"; it.deviceWidth = dw; it.deviceHeight = dh }
        tab = newTab()
        val rt = Runtime.getRuntime()
        println("start: ${used()} MB after GC (max ${rt.maxMemory() shr 20} MB)")
        val steps = if (sites != null) loads * sites.size else loads
        val fresh = System.getenv("SOAK_FRESH") == "1"; val back = System.getenv("SOAK_BACK") == "1"
        for (i in 1..steps) {
            var u = if (sites != null) sites[(i - 1) % sites.size] else if (alt != null && i % 2 == 0) alt else url
            // "url!ms": navigate away (to the next site in the list) ms after the load started, without waiting for it: a cancelled load
            val cancelMs = if (u.contains("!") && !u.startsWith("data:")) u.substringAfterLast('!').toLongOrNull() else null
            if (cancelMs != null) u = u.substringBeforeLast('!')
            loaded = CountDownLatch(1)
            if (i > 1 && System.getenv("SOAK_BUSY") != null) {
                val busy = System.getenv("SOAK_BUSY")!!.toLong()
                val old = tab.page
                Thread { try { old.evalHarness("var __t0 = Date.now(); while (Date.now() - __t0 < $busy) {}") } catch (e: Throwable) {} }.also { it.isDaemon = true }.start()
                Thread.sleep(800)
            }
            val duringLogs = if (System.getenv("SOAK_DURING") == "1" && i > 1) { val l = ArrayList<String>(); println("  before the load of ${u.take(40)} starts: live ${used()} MB"); l } else null
            logs.clear()
            if (fresh && i > 1) { tab.close(); tab = newTab() }
            val t0 = System.currentTimeMillis()
            ui.submit { tab.load(u) }.get()
            if (duringLogs != null) Thread {
                val t = System.currentTimeMillis()
                for (at in longArrayOf(300, 1500, 4000)) { val w = at - (System.currentTimeMillis() - t); if (w > 0) Thread.sleep(w); println("  during the load of ${u.take(40)} at +$at ms: live ${used()} MB") }
            }.also { it.isDaemon = true }.start()
            if (cancelMs != null) { Thread.sleep(cancelMs); println("load $i of ${u.take(60)}: cancelled after $cancelMs ms"); continue }
            val ok = loaded.await(120, TimeUnit.SECONDS); val ms = System.currentTimeMillis() - t0
            Thread.sleep(settle * 1000)
            val dwell = System.getenv("SOAK_DWELL")?.toLongOrNull() ?: 0L
            if (dwell > 0) println("  settled ${settle} s after the load of ${u.take(30)}: live ${used()} MB")
            if (dwell > 0 && u.contains(System.getenv("SOAK_DWELL_MATCH") ?: "nytimes")) {
                val d0 = System.currentTimeMillis(); val every = (System.getenv("SOAK_DWELL_EVERY")?.toLongOrNull() ?: 60L) * 1000; var nextReport = every; var k = 0
                while (System.currentTimeMillis() - d0 < dwell * 1000) {
                    scrollY = (if (k % 20 < 10) k % 10 else 10 - k % 10) * 700.0; paint(); k++
                    Thread.sleep(2000)
                    val el = System.currentTimeMillis() - d0
                    if (el >= nextReport) {
                        nextReport += every
                        println("  dwell ${el / 1000} s on ${u.take(30)}: live ${used()} MB; timers pending: ${tab.scriptsBusy}; ${runnerCounts(tab.page)}; DOM ${tab.page.doc.documentElement?.descendants()?.count()} elements, tree ${tab.page.tree?.boxes?.size} boxes")
                        if (System.getenv("SOAK_HISTO") == "1") ProcessBuilder("jcmd", ProcessHandle.current().pid().toString(), "GC.class_histogram").redirectErrorStream(true).start().inputStream.bufferedReader().readLines().filter { !it.startsWith("Picked up") }.take(16).forEach { println("      $it") }
                        System.getenv("SOAK_JSFIND")?.let { name -> jsFind(tab.page, name) }
                        System.getenv("SOAK_SIZES_AT_DWELL")?.toIntOrNull()?.let { RetainSizes.report(tab.page, it, 14) }
                    }
                }
            }
            if (System.getenv("SOAK_EXPERIMENT") != null) experiment(tab.page, ::used)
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
            if (back && sites != null && i > 1) {   // Back to the previous page and forward again, as a user does
                for (go in listOf({ tab.back() }, { tab.forward() })) { loaded = CountDownLatch(1); ui.submit { go() }.get(); loaded.await(120, TimeUnit.SECONDS); Thread.sleep(settle * 500) }
            }
            val tr = tab.page.tree
            println("load $i of ${u.take(60)}: ${if (ok) "done" else "TIMEOUT"} in $ms ms; heap before GC $peakBefore MB, after GC ${used()} MB; elements ${tr?.doc?.documentElement?.descendants()?.count()}; errors: ${logs.count { it.contains("OutOfMemory") || it.contains("failed") }}")
            if (System.getenv("SOAK_HISTO") == "1") {   // what is alive now, by class (jcmd collects first)
                val out = ProcessBuilder("jcmd", ProcessHandle.current().pid().toString(), "GC.class_histogram").redirectErrorStream(true).start().inputStream.bufferedReader().readLines()
                out.filter { !it.startsWith("Picked up") }.take(26).forEach { println("    $it") }
            }
            if (System.getenv("SOAK_JSLOG") == "1") synchronized(logs) { logs.filter { it.startsWith("js:") || it.startsWith("console:") || it.startsWith("scripts:") || it.startsWith("memory:") }.take(System.getenv("SOAK_JSLOG_N")?.toInt() ?: 60).forEach { println("    " + it.take(400)) } }
            if (System.getenv("SOAK_LOG") == "1") logs.filter { it.startsWith("load:") || it.contains("profile:") || it.contains("scripts:") }.forEach { println("    " + it.take(300)) }
        }
        if (System.getenv("SOAK_SIZES") != null) RetainSizes.report(tab.page, System.getenv("SOAK_SIZES")!!.toIntOrNull() ?: 4)
        if (System.getenv("SOAK_PATH") != null) {
            // after one more load, who still holds the previous pages' documents?
            val cur = tab.page.doc
            // SOAK_PATH=<simple class name> looks for an object of that class instead (what keeps a parse tree node alive?)
            val want = System.getenv("SOAK_PATH")!!.takeIf { it != "1" }
            val path = RefPath.find(listOf("tab" to tab, "logs" to logs), { if (want != null) it.javaClass.simpleName == want else it is app.palladium.engine.page.Page && it !== tab.page })
            println("path to a stale Document: " + (path?.joinToString("\n  ") ?: "none found"))
        }
        tab.close(); Thread.sleep(500)
        println("after close: ${used()} MB")
        System.getenv("SOAK_HOLD")?.let { Thread.sleep(it.toLong() * 1000) }
        System.exit(0)
    }
}
