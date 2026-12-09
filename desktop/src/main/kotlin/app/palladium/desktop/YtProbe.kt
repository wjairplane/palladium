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

/**
 * Loads a page with a Referer (as the self-test's `referrer` step does), taps the first element of a list of ids/classes after a wait, and prints every network
 * request whose URL contains $DUMP (default youtubei) with its headers, its body and the answer's first bytes; the log lines (media:, js:) at the end.
 * Usage (PALLADIUM_MEDIA=fake for media): YtProbe <url> <referrer> <waitBeforeTapSec> <waitAfterSec> [tapClass ...]
 */
object YtProbe {
    private var bodyN = 0
    @Volatile private var loadedRef = CountDownLatch(1)
    @JvmStatic fun main(args: Array<String>) {
        val url = args[0]; val ref = args[1]; val w1 = args[2].toLong(); val w2 = args[3].toLong(); val taps = args.drop(4)
        val dump = System.getenv("DUMP") ?: "youtubei"
        val logs = java.util.Collections.synchronizedList(ArrayList<String>())
        val platform = object : Platform by AwtPlatform { override fun log(msg: String) { logs.add("%.1f ".format(System.nanoTime() / 1e9 % 1000) + msg); if (System.getenv("LIVE") != null) System.err.println(msg.take(400)) } }
        val http = HttpClient(); System.getenv("ACCEPT_LANG")?.let { http.acceptLanguage = it }
        http.trace = { u, l -> if (dump in u) println("NET " + l.take(3000)) }
        http.replay = { req ->
            if (dump in req.url) println("  body(${req.body?.size}) of ${req.method} ${req.url.take(80)}: " + (req.body?.let { String(it, Charsets.ISO_8859_1).take(2500) }))
            if (dump in req.url && req.body != null) System.getenv("BODYDIR")?.let { d -> java.io.File(d, "body-" + req.url.substringAfter("v1/").substringBefore('?') + "-" + (bodyN++) + ".bin").writeBytes(req.body!!) }
            null
        }
        http.rewrite = { r -> if (dump in r.url) println("RESPONSE ${r.status} ${r.url.take(100)}\n  " + r.headers.entries.joinToString("\n  ") { "${it.key}: ${it.value}" } + "\n  body(${r.body.size}): " + String(r.body, Charsets.UTF_8).take(1500)); r }
        val ui = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "sim-ui") }
        val loaded = CountDownLatch(1); loadedRef = loaded
        val tab = Tab(platform, http, object : TabListener {
            override fun onLoadFinished(tab: Tab) { loadedRef.countDown() }
            override fun onScriptAction(tab: Tab, action: () -> Unit) { ui.execute(action) }
        })
        tab.javascriptEnabled = true; tab.deviceWidth = System.getenv("DW")?.toDouble() ?: 411.0; tab.deviceHeight = 785.0; System.getenv("DPR")?.let { tab.devicePixelRatio = it.toDouble() }
        System.getenv("PRELOAD")?.let { pre -> ui.submit { tab.load(pre) }.get(); Thread.sleep(12000); println("-- preloaded $pre; cookies: " + http.cookies.all().joinToString { it.name }) }
        val loaded2 = CountDownLatch(1); loadedRef = loaded2
        ui.submit { tab.load(url, referrer = ref) }.get()
        loaded2.await(120, TimeUnit.SECONDS)
        for (i in 1..w1) { Thread.sleep(1000); ui.submit { }.get() }
        if (taps.isNotEmpty()) {
            val tree = ui.submit<app.palladium.engine.layout.RenderTree> { tab.page.ensureLayout() }.get()
            val scale = tab.page.initialScale
            val vw = 411.0 / scale; val vh = 792.0 / scale
            var target: Element? = null
            for (c in taps) { target = tree.doc.documentElement!!.descendants().firstOrNull { it.getAttribute("class")?.split(' ')?.contains(c) == true || it.getAttribute("id") == c }; if (target != null) { println("tap target $c"); break } }
            if (target != null) {
                val r = app.palladium.engine.layout.Geometry.of(tree, vw, vh).clientRects(target, 0.0, 0.0).firstOrNull()
                println("rect $r")
                if (r != null) {
                    val opts = PaintOptions(0.0, 0.0, vw, vh, tab.focused, true, emptyList(), false, false)
                    val res = java.util.concurrent.LinkedBlockingQueue<String>()
                    ui.submit { val node = tab.page.hitTestTree(tree, r.x + r.w / 2, r.y + r.h / 2, opts); tab.click(node, "tap") { res.add("handled=$it") } }
                    println("tap -> " + res.poll(10, TimeUnit.SECONDS))
                }
            } else println("no tap target")
        }
        for (i in 1..w2) { Thread.sleep(1000); ui.submit { }.get() }
        synchronized(logs) { for (l in logs.filter { Regex("media:|js:|js error|tap").containsMatchIn(it) }.takeLast(80)) println("LOG " + l.take(400)) }
        tab.close(); System.exit(0)
    }
}
