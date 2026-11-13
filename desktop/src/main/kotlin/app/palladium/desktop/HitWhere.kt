package app.palladium.desktop

import app.palladium.engine.browser.Tab
import app.palladium.engine.browser.TabListener
import app.palladium.engine.dom.Element
import app.palladium.engine.layout.Geometry
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.Platform
import app.palladium.engine.paint.HitGfx
import app.palladium.engine.paint.Painter
import app.palladium.engine.paint.PaintOptions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Where an element is, three ways: the rect scripts get (Geometry), and every hit area the painter hands the hit Gfx for it or its text
 * (viewport coordinates, scrolled so that the element's geometry rect is a third of the way down). Usage: HitWhere <url> <css-like selector: tag.class or "a b"> [width=1385] [height=830] [index=0]
 */
object HitWhere {
    @JvmStatic fun main(args: Array<String>) {
        val url = args[0]; val sel = args[1]; val dw = args.getOrNull(2)?.toDouble() ?: 1385.0; val dh = args.getOrNull(3)?.toDouble() ?: 830.0; val index = args.getOrNull(4)?.toInt() ?: 0
        val platform = object : Platform by AwtPlatform { override fun log(msg: String) {} }
        val loaded = CountDownLatch(1)
        val tab = Tab(platform, HttpClient(), object : TabListener { override fun onLoadFinished(tab: Tab) { loaded.countDown() }; override fun onScriptAction(tab: Tab, action: () -> Unit) { action() } })
        tab.javascriptEnabled = System.getenv("JS") != "0"; tab.deviceWidth = dw; tab.deviceHeight = dh
        tab.load(url); loaded.await(120, TimeUnit.SECONDS); Thread.sleep(4000)
        val tr = tab.page.ensureLayout()
        val parts = sel.split(' ')
        fun m(e: Element, s: String): Boolean { val tag = s.substringBefore('.'); val cls = s.substringAfter('.', ""); return (tag.isEmpty() || e.localName == tag) && (cls.isEmpty() || cls.split('.').all { e.classList.contains(it) }) }
        val target = tr.doc.documentElement!!.descendants().filter { e -> m(e, parts.last()) && (parts.size == 1 || generateSequence(e.parent) { it.parent }.any { it is Element && m(it, parts[0]) }) }.drop(index).firstOrNull() ?: run { println("no match"); return }
        val geo = Geometry.of(tr, dw, dh)
        val r0 = geo.clientRects(target, 0.0, 0.0)
        println("element <${target.localName} ${target.attrs.entries.joinToString(" ") { it.key + "=" + it.value.take(30) }}> geometry rects (page coords): " + r0.joinToString { "x=%.1f y=%.1f w=%.1f h=%.1f".format(it.x, it.y, it.w, it.h) })
        val scrollY = (r0.first().y - dh / 3).coerceAtLeast(0.0)
        val opts = PaintOptions(0.0, scrollY, dw, dh, null, true, emptyList(), false, false)
        val g = HitGfx(r0.first().x + r0.first().w / 2, r0.first().y + r0.first().h / 2 - scrollY)   // clipped=true then means a clip excludes the rect's centre
        fun inside(n: app.palladium.engine.dom.Node?): Boolean { var x = n; while (x != null) { if (x === target) return true; x = x.parent }; return false }
        val cx = r0.first().x + r0.first().w / 2; val cy = r0.first().y + r0.first().h / 2 - scrollY
        fun nm(t: Any?): String { val e = t as? Element ?: (t as? app.palladium.engine.dom.Node)?.parent as? Element; return (if (t is Element) "" else "text in ") + (e?.let { "<${it.localName}${it.getAttribute("class")?.let { c -> "." + c.take(40) } ?: ""}>" } ?: "?") }
        g.trace = { t, x, y, w, h, clipped -> if (!clipped && cx >= x && cx < x + w && cy >= y && cy < y + h) println("  [covers centre] ${nm(t)} x=%.1f y=%.1f w=%.1f h=%.1f".format(x, y, w, h))
            if (inside(t as? app.palladium.engine.dom.Node)) println("  hit area for ${(t as? Element)?.localName ?: "text in " + (t as app.palladium.engine.dom.Node).parent?.let { (it as? Element)?.localName}}: x=%.1f y=%.1f w=%.1f h=%.1f (viewport, scrollY=%d) page y=%.1f clipped=%s".format(x, y, w, h, scrollY.toInt(), y + scrollY, clipped)) }
        Painter(tr, platform.measurer, object : app.palladium.engine.paint.PaintHost {}, opts).also { it.cullMargin = 0.0 }.paint(g)
        fun d(n: app.palladium.engine.dom.Node?) = nm(n)
        println("  page.hitTestTree at the centre: fast=${d(tab.page.hitTestTree(tr, cx, cy, opts))} full=${d(tab.page.hitTestTree(tr, cx, cy, opts, full = true))}")
        for (c in target.childElements) { val st = tr.styles[c]; println("  child <${c.localName} ${c.getAttribute("class") ?: ""}> pointer-events=${st?.pointerEvents} visibility=${st?.visibility} display=${st?.display}") }
        var q: app.palladium.engine.dom.Node? = target; while (q is Element) { val st = tr.styles[q]; println("  <${q.localName} ${q.getAttribute("class") ?: ""}> pointer-events=${st?.pointerEvents} visibility=${st?.visibility} display=${st?.display} position=${st?.position}"); q = q.parent; if (q === tr.doc.documentElement) break }
        tab.close(); System.exit(0)
    }
}
