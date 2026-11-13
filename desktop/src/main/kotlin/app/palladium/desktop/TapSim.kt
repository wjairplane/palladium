package app.palladium.desktop

import app.palladium.engine.browser.Tab
import app.palladium.engine.browser.TabListener
import app.palladium.engine.dom.Element
import app.palladium.engine.dom.Node
import app.palladium.engine.layout.Geometry
import app.palladium.engine.layout.RenderTree
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.Platform
import app.palladium.engine.paint.PaintOptions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Taps a live page the way the Android app does: a "UI thread" that every script action is posted to (after [postDelayMs]),
 * a view that keeps its own layout tree on its own thread (PageView.requestLayoutAsync), and a hit test through the same
 * engine call PageView uses, at the centre of a link's box in device pixels (scale = initial scale x [zoom]).
 * Usage: TapSim <url> [width=800] [when=after|during] [zoom=1] [postDelayMs=0] [links=3] [afterSec=4]
 */
object TapSim {
    private class View(val tab: Tab, val ui: java.util.concurrent.ScheduledExecutorService, val width: Double, val height: Double, var zoom: Double) {
        @Volatile var tree: RenderTree? = null
        @Volatile var pending = false
        @Volatile var scrollY = 0.0
        val layoutExec = Executors.newSingleThreadExecutor { r -> Thread(r, "sim-layout").also { it.isDaemon = true } }
        val scale get() = tab.page.initialScale * zoom
        fun opts() = PaintOptions(0.0, scrollY, width / scale, height / scale, tab.focused, true, emptyList(), false, false)
        /** As PageView.requestLayoutAsync (UI thread). */
        fun requestLayoutAsync() {
            val page = tab.page
            if (pending) return
            if (!page.dirty && page.tree != null) { tree = page.tree; return }
            pending = true
            layoutExec.submit {
                try { tree = page.ensureLayout() } catch (e: Throwable) { println("  layout failed: $e") }
                pending = false
                ui.execute { if (page.dirty) requestLayoutAsync() }
            }
        }
        fun hit(x: Float, y: Float): Node? { val tr = tree ?: return null; return tab.page.hitTestTree(tr, x / scale, y / scale, opts()) }
    }

    private fun describe(n: Node?): String {
        if (n == null) return "null"
        var e: Node? = n; while (e != null && e !is Element) e = e.parent
        val el = e as? Element ?: return "text"
        var a: Node? = el; while (a != null && !(a is Element && a.localName == "a" && a.hasAttribute("href"))) a = a.parent
        return "<${el.localName}${el.getAttribute("class")?.let { " class=" + it.take(30) } ?: ""}>" + ((a as? Element)?.let { " in <a href=${it.getAttribute("href")}>" } ?: " (no link)")
    }

    @JvmStatic fun main(args: Array<String>) {
        val url = args.getOrNull(0) ?: "https://en.m.wikipedia.org/wiki/Cat"
        val dw = args.getOrNull(1)?.toDouble() ?: 800.0
        val whenTap = args.getOrNull(2) ?: "after"
        val zoom = args.getOrNull(3)?.toDouble() ?: 1.0
        val postDelay = args.getOrNull(4)?.toLong() ?: 0L
        val nLinks = args.getOrNull(5)?.toInt() ?: 3
        val afterSec = args.getOrNull(6)?.toLong() ?: 4L
        val logs = java.util.Collections.synchronizedList(ArrayList<String>())
        val platform = object : Platform by AwtPlatform { override fun log(msg: String) { logs.add(msg) } }
        for (i in 0 until nLinks) {
            val ui = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "sim-ui") }
            val events = LinkedBlockingQueue<String>()
            val loaded = CountDownLatch(1)
            val viewRef = arrayOfNulls<View>(1)
            val invalidatePosted = AtomicBoolean()
            val tab = Tab(platform, HttpClient(), object : TabListener {
                override fun onLoadStarted(tab: Tab, url: String) { events.add("load started $url") }
                override fun onLoadFinished(tab: Tab) { loaded.countDown(); ui.execute { viewRef[0]?.requestLayoutAsync() } }
                override fun onInvalidate(tab: Tab) { if (invalidatePosted.compareAndSet(false, true)) ui.execute { invalidatePosted.set(false); viewRef[0]?.requestLayoutAsync() } }
                override fun onOpenInNewTab(tab: Tab, url: String) { events.add("new tab $url") }
                override fun onUrlChanged(tab: Tab) { events.add("url changed ${tab.url}"); onInvalidate(tab) }
                override fun onScrollTo(tab: Tab, y: Double) { events.add("scroll to ${y.toInt()}") }
                override fun onScriptAction(tab: Tab, action: () -> Unit) { ui.schedule(action, postDelay, TimeUnit.MILLISECONDS) }
            })
            tab.javascriptEnabled = System.getenv("JS") != "0"; tab.deviceWidth = dw; tab.deviceHeight = 800.0
            val view = View(tab, ui, dw, 800.0, zoom); viewRef[0] = view
            ui.submit { tab.load(url) }.get()
            if (whenTap == "after") { loaded.await(120, TimeUnit.SECONDS); Thread.sleep(afterSec * 1000) }
            else { val end = System.currentTimeMillis() + 60000; while (!(tab.loading && tab.page.tree != null && tab.page.doc.body != null) && System.currentTimeMillis() < end) Thread.sleep(20); Thread.sleep(300) }
            ui.submit { view.requestLayoutAsync() }.get(); val e0 = System.currentTimeMillis(); while (view.tree == null && System.currentTimeMillis() - e0 < 20000) Thread.sleep(20)
            val tree = view.tree
            if (tree == null) { println("no tree"); tab.close(); continue }
            fun cls(e: Element, c: String) = (e.getAttribute("class") ?: "").split(' ').contains(c)
            val links = tree.doc.documentElement!!.descendants().filter { it.localName == "a" && (it.getAttribute("href") ?: "").contains("/wiki/") && !(it.getAttribute("href") ?: "").substringAfter("/wiki/").contains(':') && !(it.getAttribute("href") ?: "").contains('#') && generateSequence(it.parent) { p -> p.parent }.any { p -> p is Element && p.localName == "p" } }.toList()
            println("doc ${tree.doc.url}: ${tree.doc.documentElement!!.descendants().count { it.localName == "a" }} anchors, ${links.size} article links, loading=${tab.loading}, title=${tab.page.title}")
            if (i == 0) for (m in tree.doc.documentElement!!.descendants().filter { it.localName == "label" && cls(it, "main-menu-mask") }.toList()) {
                val st = tree.styles[m]; val b = tree.boxes[m]
                println("MASK attrs=${m.attrs} parent=<${(m.parent as? Element)?.localName} class=${(m.parent as? Element)?.getAttribute("class")?.take(60)}> display=${st?.display} pos=${st?.position} opacity=${st?.opacity} vis=${st?.visibility} pe=${st?.pointerEvents} bg=${st?.backgroundColor?.toString(16)} z=${st?.zIndex} box=${b?.let { it.w.toString() + "x" + it.h }}")
                val cb = (m.parent as? Element)?.descendants()?.firstOrNull { it.localName == "input" }
                println("  sibling checkbox: ${cb?.attrs} checked=${cb?.let { app.palladium.engine.browser.Forms.isChecked(it) }}")
            }
            val a = links.getOrNull(i * 2) ?: links.getOrNull(i)
            if (a == null) { println("no link $i"); tab.close(); continue }
            val scale = view.scale
            val vwC = dw / scale; val vhC = 800.0 / scale
            val geo = Geometry.of(tree, vwC, vhC)
            val doc0 = geo.clientRects(a, 0.0, 0.0).firstOrNull()
            if (doc0 == null) { println("link $i ${a.getAttribute("href")}: not rendered"); tab.close(); continue }
            view.scrollY = (doc0.y - vhC / 3).coerceAtLeast(0.0)
            val r = geo.clientRects(a, 0.0, view.scrollY).first()
            val cx = r.x + r.w / 2; val cy = r.y + r.h / 2
            events.clear(); logs.clear()
            val href = a.getAttribute("href")
            val answer = LinkedBlockingQueue<String>()
            val t0 = System.nanoTime()
            ui.submit {
                val node = view.hit((cx * scale).toFloat(), (cy * scale).toFloat())
                answer.add("hit ${describe(node)} at css ($cx,$cy) scroll ${view.scrollY.toInt()} scale ${"%.2f".format(scale)}")
                tab.click(node) { answer.add("handled=$it after ${(System.nanoTime() - t0) / 1_000_000} ms") }
            }
            val sb = StringBuilder()
            var msg = answer.poll(10, TimeUnit.SECONDS); while (msg != null) { sb.append("\n    ").append(msg); msg = answer.poll(1, TimeUnit.SECONDS) }
            Thread.sleep(1500)
            println("[$whenTap zoom=$zoom delay=$postDelay] link $i <a href=$href> loading=${tab.loading}:$sb\n    events=${events.toList()} tab.url=${tab.url}\n    log=${logs.filter { it.contains("js:") || it.contains("tap:") || it.startsWith("load:") }.takeLast(4)}")
            tab.close()
        }
        System.exit(0)
    }
}
