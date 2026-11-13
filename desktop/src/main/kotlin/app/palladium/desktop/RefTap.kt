package app.palladium.desktop

import app.palladium.engine.browser.Tab
import app.palladium.engine.browser.TabListener
import app.palladium.engine.dom.Element
import app.palladium.engine.layout.Geometry
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.Platform
import app.palladium.engine.paint.PaintOptions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Taps the first element matching a small selector on a live page (JS as env JS), then reports what the page did: tap line, js errors,
 * elements the page added, and their style and box a few seconds later, then a second tap away from it (dismiss).
 * Usage: RefTap <url> <selector: "sup.reference a" | "#id" | "tag.class" (a space = descendant)> [width=800] [height=800] [waitSec=3] [index=0]
 */
object RefTap {
    private fun matches(e: Element, s: String): Boolean {
        var rest = s; var tag = ""; var id = ""; val cls = ArrayList<String>()
        val m = Regex("([a-zA-Z][a-zA-Z0-9-]*)?((?:[.#][^.#]+)*)").matchEntire(rest) ?: return false
        tag = m.groupValues[1]
        for (p in Regex("[.#][^.#]+").findAll(m.groupValues[2])) { if (p.value[0] == '#') id = p.value.drop(1) else cls.add(p.value.drop(1)) }
        return (tag.isEmpty() || e.localName == tag) && (id.isEmpty() || e.getAttribute("id") == id) && cls.all { e.classList.contains(it) }
    }
    private fun find(root: Element, sel: String, index: Int): Element? {
        val parts = sel.split(' ').filter { it.isNotEmpty() }
        return root.descendants().filter { e -> matches(e, parts.last()) && (parts.size == 1 || run { var ok = parts.size - 2; var p = e.parent; while (p != null && ok >= 0) { if (p is Element && matches(p, parts[ok])) ok--; p = p.parent }; ok < 0 }) }.drop(index).firstOrNull()
    }
    private fun selText(s: app.palladium.engine.css.Selector): String = s.compounds.joinToString("") { c ->
        (when (c.comb) { app.palladium.engine.css.Comb.DESCENDANT -> " "; app.palladium.engine.css.Comb.CHILD -> " > "; app.palladium.engine.css.Comb.NEXT -> " + "; app.palladium.engine.css.Comb.SUBSEQUENT -> " ~ "; else -> "" }) +
        c.parts.joinToString("") { p -> when (p) {
            is app.palladium.engine.css.Simple.Type -> p.name; app.palladium.engine.css.Simple.Universal -> "*"; is app.palladium.engine.css.Simple.Id -> "#" + p.id; is app.palladium.engine.css.Simple.Class -> "." + p.cls
            is app.palladium.engine.css.Simple.Attr -> "[" + p.name + (p.op ?: "") + p.value + "]"; is app.palladium.engine.css.Simple.Pseudo -> ":" + p.name + (p.arg?.let { "($it)" } ?: ""); is app.palladium.engine.css.Simple.PseudoElement -> "::" + p.name } } }
    private fun desc(e: Element) = "<${e.localName}${e.getAttribute("id")?.let { " id=$it" } ?: ""}${e.getAttribute("class")?.let { " class=" + it.take(60) } ?: ""}>"

    @JvmStatic fun main(args: Array<String>) {
        val url = args[0]; val sel = args[1]
        val dw = args.getOrNull(2)?.toDouble() ?: 800.0; val dh = args.getOrNull(3)?.toDouble() ?: 800.0
        val waitSec = args.getOrNull(4)?.toLong() ?: 3L; val index = args.getOrNull(5)?.toInt() ?: 0
        val logs = java.util.Collections.synchronizedList(ArrayList<String>())
        val platform = object : Platform by AwtPlatform { override fun log(msg: String) { logs.add("%.1f ".format(System.nanoTime() / 1e9 % 1000) + msg) } }
        val ui = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "sim-ui") }
        val loaded = CountDownLatch(1)
        val tab = Tab(platform, HttpClient(), object : TabListener {
            override fun onLoadFinished(tab: Tab) { loaded.countDown() }
            override fun onScriptAction(tab: Tab, action: () -> Unit) { ui.execute(action) }
            override fun onUrlChanged(tab: Tab) { logs.add("url -> ${tab.url}") }
            override fun onScrollTo(tab: Tab, y: Double) { logs.add("scroll to ${y.toInt()}") }
        })
        tab.javascriptEnabled = System.getenv("JS") != "0"; tab.deviceWidth = dw; tab.deviceHeight = dh
        ui.submit { tab.load(url) }.get()
        loaded.await(120, TimeUnit.SECONDS); Thread.sleep(4000)
        fun layout() = ui.submit<app.palladium.engine.layout.RenderTree> { tab.page.ensureLayout() }.get()
        var tree = layout()
        val scale = tab.page.initialScale
        val target = find(tree.doc.documentElement!!, sel, index)
        if (target == null) { println("no match for '$sel'"); tab.close(); System.exit(1); return }
        // PROBE_BEFORE / PROBE_AFTER: JS files run in the page's realm (on its script thread) before the tap and after the wait; console.log goes to the log
        fun probe(env: String) { System.getenv(env)?.let { f -> val code = java.io.File(f).readText(); try {
            val sf = app.palladium.engine.page.Page::class.java.getDeclaredField("scripts").also { it.isAccessible = true }; val sr = sf.get(tab.page)
            val rf = sr.javaClass.getDeclaredField("realm").also { it.isAccessible = true }
            val run = sr.javaClass.getMethod("runEvent", kotlin.jvm.functions.Function0::class.java)
            val realm = rf.get(sr) as app.palladium.engine.js.Realm
            run.invoke(sr, { try { realm.runScript(code) } catch (e: Throwable) { logs.add("probe failed: $e") } })
            Thread.sleep(400); synchronized(logs) { for (l in logs.filter { it.contains("console:") || it.contains("probe failed") }.takeLast(10)) println("  $env: " + l.substringAfter(' ')) }
        } catch (e: Throwable) { println("probe reflection failed: $e") } } }
        probe("PROBE_BEFORE"); Thread.sleep(500)
        val before = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Element, Boolean>()); tree.doc.documentElement!!.descendants().forEach { before.add(it) }
        val vw = dw / scale; val vh = dh / scale
        val geo = Geometry.of(tree, vw, vh)
        val r0 = geo.clientRects(target, 0.0, 0.0).firstOrNull()
        println("page ${url} width=$dw initialScale=${"%.3f".format(scale)} layoutWidth=${tab.page.layoutWidth} js=${tab.javascriptEnabled}; target ${desc(target)} rect=${r0?.let { "x=%.1f y=%.1f w=%.1f h=%.1f".format(it.x, it.y, it.w, it.h) }}")
        if (r0 == null) { tab.close(); System.exit(1); return }
        val scrollY = (r0.y - vh / 3).coerceAtLeast(0.0)
        fun tap(cx: Double, cy: Double, label: String) {
            val opts = PaintOptions(0.0, scrollY, vw, vh, tab.focused, true, emptyList(), false, false)
            val res = java.util.concurrent.LinkedBlockingQueue<String>()
            ui.submit {
                val node = tab.page.hitTestTree(tree, cx, cy, opts)
                logs.add("[$label] hit ${(node as? Element ?: node?.parent as? Element)?.let { desc(it) }}")
                tab.click(node, "($cx,$cy)") { res.add("handled=$it") }
            }
            println("[$label] " + (res.poll(10, TimeUnit.SECONDS) ?: "no answer in 10 s"))
        }
        val r = geo.clientRects(target, 0.0, scrollY).first()
        logs.clear()
        // the rect Geometry reports can sit a few px off what is painted (justified lines, raised text): look for a point that really hits the target
        var px = r.x + r.w / 2; var py = r.y + r.h / 2
        run {
            val opts = PaintOptions(0.0, scrollY, vw, vh, tab.focused, true, emptyList(), false, false)
            fun inTarget(n: app.palladium.engine.dom.Node?): Boolean { var x = n; while (x != null) { if (x === target) return true; x = x.parent }; return false }
            if (!inTarget(ui.submit<app.palladium.engine.dom.Node?> { tab.page.hitTestTree(tree, px, py, opts) }.get())) {
                var found = false
                val wide = System.getenv("SCANALL") != null
                var yy = if (wide) r.y - 70 else r.y - 20; while (yy < (if (wide) r.y + 70 else r.y + r.h + 20) && !found) { var xx = if (wide) 0.0 else r.x - 30; while (xx < (if (wide) vw else r.x + r.w + 30) && !found) { if (inTarget(ui.submit<app.palladium.engine.dom.Node?> { tab.page.hitTestTree(tree, xx, yy, opts) }.get())) { px = xx; py = yy; found = true }; xx += if (wide) 4.0 else 2.0 }; yy += if (wide) 3.0 else 2.0 }
                println("Geometry rect centre missed the target; hit-scan ${if (found) "found it at ($px,$py) vs rect ${r.x},${r.y} ${r.w}x${r.h}" else "found nothing near it"}")
            }
        }
        if (System.getenv("SCANROW") != null) {
            val opts = PaintOptions(0.0, scrollY, vw, vh, tab.focused, true, emptyList(), false, false)
            val sb = StringBuilder(); var xx = 40.0
            while (xx < vw) { val n = ui.submit<app.palladium.engine.dom.Node?> { tab.page.hitTestTree(tree, xx, py, opts) }.get(); val el = n as? Element ?: n?.parent as? Element; sb.append(el?.localName ?: "-").append(' '); xx += 20.0 }
            println("row y=$py (scrollY=${scrollY.toInt()}): $sb")
        }
        tap(px, py, "tap 1")
        for (i in 1..waitSec.toInt()) { Thread.sleep(1000); ui.submit { }.get() }
        probe("PROBE_AFTER"); Thread.sleep(1500)
        tree = layout()
        val added = tree.doc.documentElement!!.descendants().filter { it !in before }.toList()
        println("added ${added.size} elements after the tap (+${waitSec}s); body children: " + tree.doc.body!!.childElements.takeLast(6).joinToString { desc(it) })
        for (e in added.filter { it.localName == "link" || it.localName == "script" }) println("  added <${e.localName}> ${e.attrs.entries.joinToString(" ") { it.key + "=" + it.value.take(160) }}")
        for (e in added.filter { a -> a.parent !in added }.take(12)) {
            val st = tree.styles[e]; val b = tree.boxes[e]
            val pos = b?.let { Geometry.of(tree, vw, vh).clientRects(e, 0.0, scrollY).firstOrNull() }
            println("  ${desc(e)} display=${st?.display} pos=${st?.position} vis=${st?.visibility} op=${st?.opacity} z=${st?.zIndex} transform=${st?.transform?.size} box=${b?.let { "${it.w.toInt()}x${it.h.toInt()}" }} rect=$pos text='${e.textContent.take(80).replace('\n', ' ')}'")
        }
        for (e in tree.doc.documentElement!!.descendants().filter { it.getAttribute("class")?.let { c -> Regex("drawer|popup|preview|overlay|mask|panel").containsMatchIn(c) } == true && it.localName != "script" }.take(12)) {
            val st = tree.styles[e]; val b = tree.boxes[e]
            println("  [by class] ${desc(e)} display=${st?.display} pos=${st?.position} vis=${st?.visibility} op=${st?.opacity} box=${b?.let { "${it.w.toInt()}x${it.h.toInt()}" }}")
        }
        // PNG=file: what is on screen now (viewport at scrollY, as the page shows it), painted with the Java2D backend
        fun snapshot(tag: String) = System.getenv("PNG")?.let { f ->
            val img = java.awt.image.BufferedImage(dw.toInt(), dh.toInt(), java.awt.image.BufferedImage.TYPE_INT_ARGB)
            val g2 = AwtGfx(img.createGraphics(), img.width, img.height)
            tab.page.paintTree(tree, g2, PaintOptions(0.0, scrollY, vw, vh, null, true, emptyList(), false, false))
            javax.imageio.ImageIO.write(img, "png", java.io.File(f.replace(".png", "-$tag.png"))); println("wrote " + f.replace(".png", "-$tag.png"))
        }
        snapshot("after-tap")
        // where the overlay is and what a tap lands on: FOLLOW="selector" shows that element's rect and the hit at its centre, then taps (10,10) (outside) and reports again
        System.getenv("FOLLOW")?.let { fsel ->
            fun report(tag: String) {
                tree = layout()
                val fe = find(tree.doc.documentElement!!, fsel, 0)
                val gg = Geometry.of(tree, vw, vh)
                val rr = fe?.let { gg.clientRects(it, 0.0, scrollY).firstOrNull() }
                val opts = PaintOptions(0.0, scrollY, vw, vh, tab.focused, true, emptyList(), false, false)
                val ctr = rr?.let { ui.submit<app.palladium.engine.dom.Node?> { tab.page.hitTestTree(tree, it.x + it.w / 2, it.y + it.h / 2, opts) }.get() }
                val corner = ui.submit<app.palladium.engine.dom.Node?> { tab.page.hitTestTree(tree, 10.0, 10.0, opts) }.get()
                println("[$tag] '$fsel' ${fe?.let { desc(it) }} vis=${fe?.let { tree.styles[it]?.visibility }} pos=${fe?.let { tree.styles[it]?.position }} display=${fe?.let { tree.styles[it]?.display }} top=${fe?.let { tree.styles[it]?.top }} rect=${rr?.let { "x=${it.x.toInt()} y=${it.y.toInt()} w=${it.w.toInt()} h=${it.h.toInt()}" }} viewport=${vw.toInt()}x${vh.toInt()}; bg=${fe?.let { "#%08x raw=%s color=#%08x".format(tree.styles[it]?.backgroundColor ?: 0, tree.styles[it]?.raw?.get("background-color") ?: tree.styles[it]?.raw?.get("background"), tree.styles[it]?.color ?: 0) }}; hit at its centre: ${(ctr as? Element ?: ctr?.parent as? Element)?.let { desc(it) }}; hit at (10,10): ${(corner as? Element ?: corner?.parent as? Element)?.let { desc(it) }}")
            }
            report("overlay open")
            // WHY=prop: the page's rules that match the FOLLOW element and declare prop, with the @media / @supports / @layer they sit in
            System.getenv("WHY")?.let { prop ->
                val fe = find(tree.doc.documentElement!!, fsel, 0)
                fun walk(rules: List<app.palladium.engine.css.Rule>, ctx: String, sheet: Int) { for (r in rules) when (r) {
                    is app.palladium.engine.css.StyleRule -> if (fe != null && r.decls.any { it.prop == prop } && r.selectors.any { try { it.matches(fe) } catch (e: Throwable) { false } }) println("  [why] sheet $sheet $ctx ${r.selectors.joinToString(", ") { selText(it) }.take(200)} { ${r.decls.filter { it.prop == prop }.joinToString("; ") { it.prop + ": " + it.value + if (it.important) " !important" else "" }} }")
                    is app.palladium.engine.css.MediaRule -> walk(r.rules, "$ctx @media ${r.query}", sheet)
                    is app.palladium.engine.css.SupportsRule -> walk(r.rules, "$ctx @supports ${r.cond}", sheet)
                    is app.palladium.engine.css.LayerRule -> walk(r.rules, "$ctx @layer ${r.name}", sheet); else -> {} } }
                tab.page.sheets.forEachIndexed { i, (sh, media) -> walk(sh.rules, if (media.isEmpty()) "" else "[media=$media]", i) }
                println("  [why] html class='${tree.doc.documentElement?.getAttribute("class")}' env.dark=${tab.darkMode}")
            }
            run { val (tx, ty) = (System.getenv("TAP2") ?: "10,10").split(",").map { it.toDouble() }; tap(tx, ty, "tap 2 outside") }; Thread.sleep(2500); ui.submit { }.get()
            report("after tap outside"); snapshot("after-dismiss")
            for (l in logs.filter { it.contains("tap:") || it.contains("js ") || it.contains("PROBE") }.takeLast(8)) println("  " + l.take(600))
        }
        println("--- log (tap/js/script lines) ---")
        for (l in logs.filter { Regex("tap:|js |js:|error|scripts:|\\[tap|url ->|scroll to|console:|probe").containsMatchIn(it) }.takeLast(30)) println("  " + l)
        tab.close(); System.exit(0)
    }
}
