package app.palladium.desktop

import app.palladium.engine.browser.Tab
import app.palladium.engine.browser.TabListener
import app.palladium.engine.net.HttpClient
import app.palladium.engine.net.Response
import app.palladium.engine.page.Platform
import app.palladium.engine.paint.PaintOptions
import java.awt.image.BufferedImage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Loads a page in a live [Tab] the way the app does (Android user agent, JavaScript on, a layout thread relaying out on
 * every invalidation and a "UI" thread painting) and reports where the time went, plus a sampling profile of the engine's
 * threads. Usage: profile <url|file> [deviceWidth] [secondsAfterLoad]
 */
object LoadProfile {
    @JvmStatic fun main(args: Array<String>) {
        val src = args.getOrNull(0) ?: error("usage: profile <url|file> [width] [seconds after load]")
        val dw = args.getOrNull(1)?.toDouble() ?: 412.0
        val after = args.getOrNull(2)?.toLong() ?: 5
        val logs = java.util.Collections.synchronizedList(ArrayList<String>())
        val undefRingHolder = arrayOf(java.util.ArrayDeque<String>())
        val platform = object : Platform by AwtPlatform {
            override fun log(msg: String) { if (msg.startsWith("js error:") && (System.getenv("JS_TRACE_UNDEFREADS") == "1" || System.getenv("JS_TRACE_READS") == "1" || System.getenv("JS_TRACE_CALLS") == "1")) synchronized(undefRingHolder[0]) { System.err.println("recent undefined reads: " + undefRingHolder[0].joinToString(" ")) }; logs.add("%6d %s".format(System.currentTimeMillis() - t0, msg)); if (System.getenv("PROFILE_LOG") == "1") System.err.println(msg) }
        }
        val http = HttpClient(); Snapshot.install(http)
        // PROFILE_LANG=en-GB,en: Accept-Language / navigator.languages (the tablet in the field is en-GB); PROFILE_UA=desktop|<ua string>
        System.getenv("PROFILE_LANG")?.let { http.acceptLanguage = HttpClient.acceptLanguageFor(it.split(',')) }
        System.getenv("PROFILE_UA")?.let { http.userAgent = if (it == "desktop") HttpClient.DESKTOP_UA else it }
        // JS_TRACE_CAUGHT=1: every exception a page script's catch receives (message, where thrown, where caught) on stderr
        if (System.getenv("JS_TRACE_CAUGHT") == "1") app.palladium.engine.js.JsDebug.caught = { ex, f -> System.err.println("caught: " + app.palladium.engine.js.JsDebug.describeCaught(ex, f)) }
        // JS_TRACE_UNDEF=1: the name of every global the page read that is undefined (to find the constructor a fingerprinting script wanted)
        if (System.getenv("JS_TRACE_UNDEF") == "1") app.palladium.engine.js.JsDebug.undefinedGlobalRead = { System.err.println("undef-global: $it" + (if ((app.palladium.engine.js.Realm.currentOrNull()?.hostPage as? app.palladium.engine.page.Page)?.parentPage != null) "  [frame]" else "")) }
        // JS_TRACE_UNDEFREADS=1: the last 40 string-keyed property reads that found nothing (on any object), printed before each "js error:" line
        val undefRing = undefRingHolder[0]
        if (System.getenv("JS_TRACE_UNDEFREADS") == "1") app.palladium.engine.js.JsDebug.undefinedRead = { o, n -> if (n.isNotEmpty() && !n[0].isDigit() && '=' !in n) synchronized(undefRing) { if (undefRing.size >= 40) undefRing.removeFirst(); undefRing.addLast((try { ((o.getProto()?.getOwnData("constructor") as? app.palladium.engine.js.JSObject)?.getOwnData("name") as? String) ?: "?" } catch (e: Throwable) { "?" }) + "." + n) } }
        // JS_TRACE_READS=1: ring of the last 60 computed-key reads (receiver class.name:type of value), printed before each "js error:" (shares the ring above)
        if (System.getenv("JS_TRACE_READS") == "1") app.palladium.engine.js.JsDebug.anyRead = { o, n, v -> try { if (n.isNotEmpty() && !n[0].isDigit() && '=' !in n && n.length < 40) synchronized(undefRing) { if (undefRing.size >= 60) undefRing.removeFirst(); undefRing.addLast((try { ((o.getProto()?.getOwnData("constructor") as? app.palladium.engine.js.JSObject)?.getOwnData("name") as? String) ?: "?" } catch (e: Throwable) { "?" }) + "." + n + ":" + (if (v === app.palladium.engine.js.Undefined) "undef" else if (v is app.palladium.engine.js.JSObject && v.isCallable) "fn" else "v")) } } catch (e: Throwable) { System.err.println("trace hook failed: $e") } }
        // JS_TRACE_EMPTYERR=1: every `new TypeError` without a message made by script: the arguments of the function that made it (a type assertion in obfuscated code)
        if (System.getenv("JS_TRACE_EMPTYERR") == "1") app.palladium.engine.js.JsDebug.emptyError = { name, f -> try { if (f != null) { fun d(v: Any?): String = when (v) { null, app.palladium.engine.js.Undefined -> "undefined"; app.palladium.engine.js.JSNull -> "null"; is app.palladium.engine.js.JSObject -> (if (v.isCallable) "fn " else "obj ") + ((v.getOwnData("name") as? String) ?: ((v.getProto()?.getOwnData("constructor") as? app.palladium.engine.js.JSObject)?.getOwnData("name") as? String) ?: "?") + "{" + v.ownKeys().take(6).joinToString(",") + "}"; else -> v.javaClass.simpleName + ":" + v.toString().take(40) }
            System.err.println("empty $name in ${f.code.name} (${f.code.fileName.takeLast(12)}:${f.code.lineAt(maxOf(f.pc - 1, 0))}:${f.code.colAt(maxOf(f.pc - 1, 0))}) args=" + (0 until f.argc).joinToString(" | ") { d(f.args[it]) }) } } catch (e: Throwable) { System.err.println("hook failed: $e") } }
        // JS_TRACE_CALLS=1: ring of the last 60 native calls (name on <this class> -> result type), printed before each "js error:"
        if (System.getenv("JS_TRACE_CALLS") == "1") app.palladium.engine.js.JsDebug.nativeCall = { f, t, r, args -> try { fun cn(v: Any?): String = when (v) { null, app.palladium.engine.js.Undefined -> "undef"; app.palladium.engine.js.JSNull -> "null"; is app.palladium.engine.js.JSObject -> if (v.isCallable) "fn:" + ((v.getOwnData("name") as? String) ?: "") else ((v.getProto()?.getOwnData("constructor") as? app.palladium.engine.js.JSObject)?.getOwnData("name") as? String) ?: "obj"; else -> v.javaClass.simpleName }
            val nm = f.getOwnData("name") as? String ?: ""; if (nm !in setOf("charCodeAt", "slice", "fromCharCode", "apply", "now", "isNaN", "call", "bind", "hasOwnProperty", "push", "pop", "splice", "includes", "indexOf", "join", "atob", "get", "set", "has", "add", "String", "toString", "repeat", "startsWith", "concat", "defineProperty", "get length", "floor", "max", "min", "random", "parseInt", "substring", "charAt", "map", "forEach", "keys", "isArray") || (nm == "toString" && t is app.palladium.engine.js.JSObject && t.isCallable)) synchronized(undefRing) { if (undefRing.size >= 400000) undefRing.removeFirst(); undefRing.addLast((if ((app.palladium.engine.js.Realm.currentOrNull()?.hostPage as? app.palladium.engine.page.Page)?.parentPage != null) "F " else "T ") + "$nm@${cn(t)}(${args.take(2).joinToString(",") { cn(it) }})->${cn(r)}") } } catch (e: Throwable) {} }
        if (System.getenv("JS_TRACE_WINDOW") == "1") app.palladium.engine.js.JsDebug.windowRead = { k -> System.err.println("windowproxy.get " + k) }
        // JS_TRACE_EVAL=1: the first 400 characters of every eval'd string
        if (System.getenv("JS_TRACE_EVAL") == "1") app.palladium.engine.js.JsDebug.evalSource = { System.err.println((if ((app.palladium.engine.js.Realm.currentOrNull()?.hostPage as? app.palladium.engine.page.Page)?.parentPage != null) "[frame] " else "") + "eval: len=" + it.length + " " + (if (System.getenv("JS_TRACE_EVAL_FULL") != null) it else it.take(400)).replace('\n', ' ')) }
        // PROFILE_NET=1: every request that is not a plain GET (and every request to a path containing PROFILE_NET_URL) with its body, on stderr
        if (System.getenv("PROFILE_NET") == "1") { val prev = http.replay; val only = System.getenv("PROFILE_NET_URL")
            http.replay = { req -> if ((req.method != "GET" && req.method != "OPTIONS") || (only != null && only in req.url)) System.err.println("net: ${req.method} ${req.url}" + (req.body?.let { "\n  body: " + String(it, Charsets.UTF_8).take(3000) } ?: "")); prev?.invoke(req) } }   // SNAP=<dir>: record the load's responses, replay them in later runs
        val done = CountDownLatch(1)
        val layoutExec = Executors.newSingleThreadExecutor { r -> Thread(r, "palladium-layout").also { it.isDaemon = true; app.palladium.engine.page.Profiler.watch(it) } }
        val ui = Executors.newSingleThreadExecutor { r -> Thread(r, "ui").also { it.isDaemon = true } }
        val layouts = java.util.concurrent.atomic.AtomicLong(); val layoutNs = java.util.concurrent.atomic.AtomicLong()
        val paints = java.util.concurrent.atomic.AtomicLong(); val paintNs = java.util.concurrent.atomic.AtomicLong(); val maxPaint = java.util.concurrent.atomic.AtomicLong()
        val invalidations = java.util.concurrent.atomic.AtomicLong()
        val pending = java.util.concurrent.atomic.AtomicBoolean()
        lateinit var tab: Tab
        val img = BufferedImage(dw.toInt(), 900, BufferedImage.TYPE_INT_ARGB)
        fun paint() = ui.execute {
            val p = tab.page; val tr = p.tree ?: return@execute
            val a = System.nanoTime()
            val g = app.palladium.engine.paint.ContentCountingGfx(AwtGfx(img.createGraphics(), img.width, img.height))
            try { p.paintTree(tr, g, PaintOptions(0.0, 0.0, p.layoutWidth, 900.0 / p.initialScale)) } catch (e: Exception) {}
            val d = System.nanoTime() - a; paints.incrementAndGet(); paintNs.addAndGet(d); if (d > maxPaint.get()) maxPaint.set(d)
            if (g.content > 0 && contentDoc !== tr.doc && tr.doc === p.doc && p.timing.startNanos != 0L) { contentDoc = tr.doc; val ms = (System.nanoTime() - p.timing.startNanos) / 1_000_000; p.timing.firstContentMs = ms; platform.log("paint: first content at $ms ms after the load started (page ${p.contentHeight.toInt()} px tall)") }
            if (firstFrameDoc !== tr.doc && contentDoc !== tr.doc && tr.doc === p.doc && p.timing.startNanos != 0L) { firstFrameDoc = tr.doc; platform.log("paint: first frame, ${g.content} text runs/images (page ${p.contentHeight.toInt()} px tall)")
                if (System.getenv("PROFILE_DEBUG") == "1") { val b = tr.doc.body; platform.log("debug: html class='${tr.doc.documentElement?.getAttribute("class")}' body children ${b?.childElements?.size} sheets ${p.sheets.size}: " + (b?.childElements?.take(8)?.joinToString { "<${it.localName} ${it.getAttribute("id") ?: ""}.${it.getAttribute("class") ?: ""} display=${tr.styles[it]?.display} h=${tr.boxes[it]?.h}>" } ?: "")) } }
        }
        val listener = object : TabListener {
            override fun onInvalidate(tab: Tab) {
                invalidations.incrementAndGet()
                if (!pending.compareAndSet(false, true)) return
                layoutExec.execute {
                    val p = tab.page
                    val a = System.nanoTime()
                    if (p.dirty || p.tree == null) { p.ensureLayout(); layouts.incrementAndGet(); layoutNs.addAndGet(System.nanoTime() - a) }
                    pending.set(false)
                    paint()
                }
            }
            override fun onLoadFinished(tab: Tab) { done.countDown() }
            override fun onLoadFailed(tab: Tab, url: String, error: String) { platform.log("load failed: $error"); done.countDown() }
        }
        // PROFILE_WARMUP=1: load the page once first, so the numbers are not those of a cold JIT
        if (System.getenv("PROFILE_WARMUP") == "1") {
            val w = CountDownLatch(1)
            val wt = Tab(AwtPlatform, HttpClient(), object : TabListener { override fun onLoadFinished(tab: Tab) { w.countDown() } })
            wt.javascriptEnabled = true; wt.deviceWidth = dw; wt.deviceHeight = 800.0
            wt.load(src); w.await(180, TimeUnit.SECONDS); Thread.sleep(1000); wt.close()
        }
        // the engine's own profiler, as the app runs it (PROFILE_ENGINE=1); its report goes to the log like the app's
        if (System.getenv("PROFILE_ENGINE") == "1") {
            app.palladium.engine.page.Profiler.enabled = true
            app.palladium.engine.page.Profiler.describeRuntime = { "desktop JVM ${System.getProperty("java.version")}" }
            val gcs = java.lang.management.ManagementFactory.getGarbageCollectorMXBeans()
            app.palladium.engine.page.Profiler.gcStats = { longArrayOf(gcs.sumOf { it.collectionCount }, gcs.sumOf { it.collectionTime }) }
            app.palladium.engine.page.Profiler.allocatedBytes = { (java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean).totalThreadAllocatedBytes }
        }
        app.palladium.engine.page.Profiler.threadAllocatedBytes = { (java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean).getThreadAllocatedBytes(Thread.currentThread().id) }
        app.palladium.engine.layout.LayoutStats.traceAll = true
        System.getenv("PROFILE_THROTTLE")?.toDoubleOrNull()?.let { app.palladium.engine.page.Page.scriptThrottle = it }   // page scripts n times slower (sleeps in proportion to the time run), as on a phone
        System.getenv("PROFILE_TP_CAP_MS")?.toLongOrNull()?.let { app.palladium.engine.page.Page.thirdPartyTaskCapMs = it; app.palladium.engine.page.Page.longTaskCapMs = maxOf(it, app.palladium.engine.page.Page.longTaskCapMs) }
        if (System.getenv("PROFILE_NOEXTEND") == "1") app.palladium.engine.page.Page.extendLongTasks = false
        System.getenv("PROFILE_BUDGET_MS")?.toLongOrNull()?.let { app.palladium.engine.page.Page.defaultScriptBudgetMs = it }   // a long budget: does a script the time budget stops finish?
        // PROFILE_SAVE=<dir>: keep every response body under <dir>/<n>-<name> plus an index; PROFILE_PATCH=<file>: lines "urlPart<TAB>old<TAB>new" replace text in matching responses
        val saveDir = System.getenv("PROFILE_SAVE")?.let { java.io.File(it).also { d -> d.mkdirs() } }
        val patches = System.getenv("PROFILE_PATCH")?.let { f -> java.io.File(f).readLines().filter { it.count { c -> c == '\t' } >= 2 }.map { it.split('\t') } } ?: emptyList()
        // PROFILE_PATCH_CMD="<command>" with PROFILE_PATCH_URL=<urlPart>: matching responses are piped through the command (stdin: the body, stdout: the new body)
        val patchCmd = System.getenv("PROFILE_PATCH_CMD"); val patchUrl = System.getenv("PROFILE_PATCH_URL") ?: ""
        if (saveDir != null || patches.isNotEmpty() || patchCmd != null) http.rewrite = { r ->
            var out = r
            val ps = patches.filter { it[0] in r.url }
            if (ps.isNotEmpty()) { var t = r.text(); for (p in ps) { platform.log((if (p[1] in t) "patched " else "patch NOT FOUND in ") + r.url.takeLast(40) + ": " + p[1].take(30)); t = t.replace(p[1], p[2]) }; out = Response(r.url, r.status, r.headers, t.toByteArray()) }
            if (patchCmd != null && patchUrl in r.url && r.status == 200) { val pr = ProcessBuilder(patchCmd.split(' ')).redirectError(ProcessBuilder.Redirect.INHERIT).start(); val body = out.body; Thread { pr.outputStream.use { it.write(body) } }.start(); val nb = pr.inputStream.readBytes(); pr.waitFor(); out = Response(r.url, r.status, r.headers, nb) }
            if (saveDir != null) synchronized(saveDir) { val n = saveDir.listFiles()!!.size; java.io.File(saveDir, "%03d-%s".format(n, r.url.substringBefore('?').substringAfterLast('/').ifEmpty { "index" }.take(60))).writeBytes(r.body); java.io.File(saveDir, "index.txt").appendText("%03d %d %s\n".format(n, r.status, r.url)) }
            out
        }
        if (System.getenv("PROFILE_FONTS") == "0") app.palladium.engine.page.Page.webFontsDefault = false
        tab = Tab(platform, http, listener)
        // PROFILE_HIDE="atMs:forMs": the page is hidden (the app is paused) at atMs after the start for forMs, then shown again, as when the user switches apps
        System.getenv("PROFILE_HIDE")?.let { spec ->
            val at = spec.substringBefore(':').toLong(); val len = spec.substringAfter(':').toLong()
            Thread { try { Thread.sleep(at); tab.visible = false; platform.log("harness: page hidden"); Thread.sleep(len); tab.visible = true; platform.log("harness: page visible") } catch (e: Throwable) {} }.also { it.isDaemon = true; it.start() }
        }
        tab.javascriptEnabled = System.getenv("PALLADIUM_JS") != "0"
        tab.deviceWidth = dw; tab.deviceHeight = 800.0
        // sampling profiler: stack of the engine threads every 5 ms
        val self = ConcurrentHashMap<String, Int>(); val incl = ConcurrentHashMap<String, Int>()
        val samples = ConcurrentHashMap<String, Int>()
        val sampling = java.util.concurrent.atomic.AtomicBoolean(true)
        val sampler = Thread {
            while (sampling.get()) {
                for ((t, st) in Thread.getAllStackTraces()) {
                    val n = t.name
                    if (!(n.startsWith("palladium-js") || n.startsWith("palladium-loader") || n.startsWith("palladium-layout") || n == "ui")) continue
                    if (t.state != Thread.State.RUNNABLE || st.isEmpty()) { samples.merge("$n (${t.state})", 1, Int::plus); continue }
                    samples.merge(n, 1, Int::plus)
                    val eng = st.firstOrNull { it.className.startsWith("app.palladium") } ?: continue
                    self.merge("$n  ${eng.className.substringAfterLast('.')}.${eng.methodName}:${eng.lineNumber}", 1, Int::plus)
                    val seen = HashSet<String>()
                    for (f in st) if (f.className.startsWith("app.palladium")) { val k = "$n  ${f.className.substringAfterLast('.').substringBefore('$')}.${f.methodName}"; if (seen.add(k)) incl.merge(k, 1, Int::plus) }
                }
                Thread.sleep(5)
            }
        }.also { it.isDaemon = true; it.start() }
        // PROFILE_JSSTACK=1: where the page's own script is, sampled every 40 ms from outside (racy but good enough): the innermost 4 JS frames
        val jsHist = ConcurrentHashMap<String, Int>()
        if (System.getenv("PROFILE_JSSTACK") == "1") Thread {
            fun field(o: Any?, n: String): Any? { if (o == null) return null; var c: Class<*>? = o.javaClass; while (c != null) { try { return c.getDeclaredField(n).also { it.isAccessible = true }.get(o) } catch (e: NoSuchFieldException) { c = c.superclass } }; return null }
            while (sampling.get()) {
                try {
                    val sr = field(tab.page, "scripts"); val realm = field(sr, "realm"); val vm = field(realm, "vm") as? app.palladium.engine.js.VM
                    vm?.jsStack(4)?.let { l -> jsHist.merge(l.joinToString(" < ") { x -> (if (x.fn.isEmpty()) "?" else x.fn) + ":" + x.line + ":" + x.col }, 1, Int::plus) }
                } catch (e: Throwable) {}
                Thread.sleep(40)
            }
        }.also { it.isDaemon = true; it.start() }
        // PROFILE_TAP="class substring@ms": a tap on the first element with that class ms after the load starts (while scripts are busy), through Tab.click as the app does
        System.getenv("PROFILE_TAP")?.let { spec ->
            val cls = spec.substringBefore('@'); val at = spec.substringAfter('@').toLongOrNull() ?: 3000L
            Thread {
                try {
                    Thread.sleep(at)
                    val el = tab.page.doc.documentElement?.deepDescendants()?.firstOrNull { (it.getAttribute("class") ?: "").contains(cls) }   // also inside shadow trees
                    if (el == null) platform.log("profile tap: no element with class containing '$cls'") else ui.execute { tab.click(el, "profile-tap") }
                } catch (e: Throwable) { platform.log("profile tap failed: $e") }
            }.also { it.isDaemon = true; it.start() }
        }
        // PROFILE_TAPS="sel@ms;sel@ms": taps in turn (sel: a class substring, or `tag=name` / `part=name`; also inside shadow trees); after each one the page is
        // given PROFILE_TAP_WAIT ms (2500), laid out and, with PROFILE_TAP_PNG=<prefix>, written to <prefix>-<n>.png. The `tap:` lines of the log say what the handlers and the default action did.
        var tapThread: Thread? = null
        System.getenv("PROFILE_TAPS")?.let { specs ->
            tapThread = Thread {
                for ((n, spec) in specs.split(';').withIndex()) try {
                    val sel = spec.substringBefore('@'); val at = spec.substringAfter('@').toLongOrNull() ?: 3000L
                    Thread.sleep(at)
                    // `sel#n` takes the n-th match (from 0); `text=Learn` matches an element whose text is exactly that and which is a button or link
                    // `key:Enter` presses a key in the focused field; `type:<selector>|<text>` types text into a field (focus and input events, no keyboard)
                    if (sel.startsWith("key:")) {
                        val f = tab.focused; if (f == null) { platform.log("profile taps #$n: no focused field for ${sel}"); continue }
                        platform.log("profile taps #$n: pressing ${sel.substring(4)} in <${f.localName}>")
                        ui.execute { tab.pressEnter(f) { tab.page.doc.let { d -> f.formValue = (f.formValue ?: "") + "\n" } } }
                        Thread.sleep(System.getenv("PROFILE_TAP_WAIT")?.toLongOrNull() ?: 2500L); continue
                    }
                    val typed = if (sel.startsWith("type:")) sel.substring(5).substringAfter('|') else null
                    val sel1 = if (sel.startsWith("type:")) sel.substring(5).substringBefore('|') else sel
                    val nth = sel1.substringAfterLast('#', "").toIntOrNull(); val sel2 = if (nth != null) sel1.substringBeforeLast('#') else sel1
                    // `<iframe selector> >>> <selector>`: the element is looked for in the document of the frame the first part leads to (also nested: a >>> b >>> c)
                    fun pick(pg: app.palladium.engine.page.Page, sel: String, n: Int?): app.palladium.engine.dom.Element? = pg.doc.documentElement?.deepDescendants()?.filter { e ->
                        when { sel.startsWith("tag=") -> e.localName == sel.substring(4); sel.startsWith("part=") -> (e.getAttribute("part") ?: "").split(' ').contains(sel.substring(5))
                            sel.startsWith("text=") -> (e.localName == "button" || e.localName == "a") && e.textContent.trim() == sel.substring(5)
                            sel.startsWith("name=") -> e.getAttribute("name") == sel.substring(5)
                            sel.startsWith("css=") -> try { app.palladium.engine.css.CssParser.parseSelectorList(sel.substring(4)).any { it.matches(e) } } catch (x: Exception) { false }
                            else -> (e.getAttribute("class") ?: "").contains(sel) } }?.toList()?.getOrNull(n ?: 0)
                    var pgNow = tab.page
                    val chain = sel2.split(">>>").map { it.trim() }
                    var el: app.palladium.engine.dom.Element? = null
                    for ((ci, part) in chain.withIndex()) {
                        el = pick(pgNow, part, if (ci == chain.size - 1) nth else null) ?: break
                        if (ci < chain.size - 1) pgNow = pgNow.frames.forElement(el)?.page ?: run { el = null; null } ?: break
                    }
                    if (typed != null && el != null) { platform.log("profile taps #$n: typing '$typed' into <${el.localName} name=${el.getAttribute("name")}>"); ui.execute { tab.typeInto(el, typed) }; Thread.sleep(System.getenv("PROFILE_TAP_WAIT")?.toLongOrNull() ?: 2500L); continue }
                    if (el == null) { platform.log("profile taps #$n: no element for '$sel'"); continue }
                    val v0 = tab.page.doc.renderVersion
                    platform.log("profile taps #$n: tapping <${el.localName}> class='${el.getAttribute("class")}' in ${if (el.treeRoot() is app.palladium.engine.dom.ShadowRoot) "a shadow tree" else "the document"}")
                    ui.execute { tab.click(el, "profile-tap-$n") }
                    Thread.sleep(System.getenv("PROFILE_TAP_WAIT")?.toLongOrNull() ?: 2500L)
                    platform.log("profile taps #$n: DOM render version ${v0} -> ${tab.page.doc.renderVersion}")
                    System.getenv("PROFILE_TAP_PNG")?.let { prefix ->
                        val pg = tab.page; val tr = pg.ensureLayout(); val sc = pg.initialScale; val hh = minOf(3000.0, pg.contentHeight * sc).toInt().coerceAtLeast(100)
                        val im = BufferedImage(dw.toInt(), hh, BufferedImage.TYPE_INT_ARGB); val g2 = im.createGraphics(); val gfx = AwtGfx(g2, im.width, im.height)
                        gfx.save(); gfx.concat(sc, 0.0, 0.0, sc, 0.0, 0.0); pg.paintTree(tr, gfx, PaintOptions(0.0, 0.0, pg.layoutWidth, hh / sc)); gfx.restore()
                        javax.imageio.ImageIO.write(im, "png", java.io.File("$prefix-$n.png"))
                    }
                } catch (e: Throwable) { platform.log("profile taps failed: $e") }
            }.also { it.isDaemon = true; it.start() }
        }
        t0 = System.currentTimeMillis()
        tab.load(if (java.io.File(src).exists()) java.io.File(src).toURI().toString() else src)
        done.await(180, TimeUnit.SECONDS)
        val loadMs = System.currentTimeMillis() - t0
        Snapshot.finish()
        Thread.sleep(after * 1000)
        // PROFILE_LOAD2=<url>: then load a second page in the same tab (cookies from the first are sent), as typing a search in the address bar does; PROFILE_LOAD2_MS waits for it
        System.getenv("PROFILE_LOAD2")?.let { u -> tab.load(u, userActivated = true); Thread.sleep(System.getenv("PROFILE_LOAD2_MS")?.toLongOrNull() ?: 9000) }
        // the taps run on their own thread at their own times: wait for the last one (and its PNG) instead of exiting under it (the earlier tool exited first, so no PNG was ever written)
        tapThread?.join(180_000)
        sampling.set(false)
        System.err.println("---- log")
        logs.toList().filter { !it.contains("console:") }.forEach { System.err.println(if (it.contains("profile:")) it else it.take(400)) }
        System.getenv("JS_TRACE_DUMP")?.let { f -> synchronized(undefRing) { java.io.File(f).writeText(undefRing.joinToString("\n")) } }   // the trace ring (JS_TRACE_CALLS / READS) written out at the end
        System.err.println("---- loaded in $loadMs ms; then ${after}s live. invalidations=${invalidations.get()} host layouts=${layouts.get()} (${layoutNs.get() / 1_000_000} ms) paints=${paints.get()} (${paintNs.get() / 1_000_000} ms, max ${maxPaint.get() / 1_000_000} ms) script layouts=${tab.page.scriptLayouts} contentH=${tab.page.contentHeight.toInt()}")
        val ls = tab.page.layoutStats
        System.err.println("---- allocation by phase: html parse ${tab.page.timing.parseBytes.get() shr 20} MB, css parse ${tab.page.timing.cssBytes.get() shr 20} MB, style ${ls.styleBytes shr 20} MB, boxes ${ls.boxBytes shr 20} MB, layout ${ls.layoutBytes shr 20} MB (all layouts, on whichever thread ran them)")
        System.err.println("---- " + ls.summary()); ls.passes.forEach { System.err.println("  $it") }
        val gcb = java.lang.management.ManagementFactory.getGarbageCollectorMXBeans(); System.err.println("---- GCs ${gcb.sumOf { it.collectionCount }}, ${gcb.sumOf { it.collectionTime }} ms")
        val mx = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        for ((t, _) in Thread.getAllStackTraces()) if (t.name.startsWith("palladium") || t.name == "ui") { val b = mx.getThreadAllocatedBytes(t.id); if (b > 10_000_000) System.err.println("allocated by ${t.name}: ${b shr 20} MB") }
        System.gc(); Thread.sleep(200); System.gc()
        val rt = Runtime.getRuntime(); System.err.println("heap in use after GC: ${(rt.totalMemory() - rt.freeMemory()) shr 20} MB")
        if (jsHist.isNotEmpty()) { System.err.println("---- page script stacks (innermost first, function:line:col)"); jsHist.entries.sortedByDescending { it.value }.take(15).forEach { System.err.println("%6d %s".format(it.value, it.key)) } }
        System.err.println("---- samples per thread (5 ms each)")
        samples.entries.sortedByDescending { it.value }.forEach { System.err.println("%6d %s".format(it.value, it.key)) }
        System.err.println("---- self (top engine frame)")
        self.entries.sortedByDescending { it.value }.take(40).forEach { System.err.println("%6d %s".format(it.value, it.key)) }
        System.err.println("---- inclusive")
        incl.entries.sortedByDescending { it.value }.take(60).forEach { System.err.println("%6d %s".format(it.value, it.key)) }
        // the UI thread's own costs on the final tree: painting (engine only, a Gfx that draws nothing) and hit testing
        val p = tab.page; val tr = p.tree
        if (tr != null) for (y in listOf(0.0, 1000.0, 3000.0, p.contentHeight / 2)) {
            val opts = PaintOptions(0.0, y, p.layoutWidth, 800.0 / p.initialScale)
            var a = System.nanoTime(); repeat(10) { p.paintTree(tr, app.palladium.engine.paint.HitGfx(-1.0, -1.0), opts) }; val pt = (System.nanoTime() - a) / 10_000_000.0
            a = System.nanoTime(); repeat(10) { p.hitTestTree(tr, 100.0, 300.0, opts) }; val ht = (System.nanoTime() - a) / 10_000_000.0
            val counts = HashMap<String, Int>()
            val cg = object : app.palladium.engine.paint.Gfx by app.palladium.engine.paint.HitGfx(-1.0, -1.0) {
                override fun saveLayer(alpha: Double, colorMatrix: FloatArray?, blur: Double) { counts.merge("saveLayer", 1, Int::plus) }
                override fun setMaskMode(on: Boolean) { if (on) counts.merge("mask", 1, Int::plus) }
                override fun drawText(text: String, x: Double, baselineY: Double, font: app.palladium.engine.layout.FontSpec, color: Int, letterSpacing: Double) { counts.merge("text", 1, Int::plus) }
                override fun drawShadow(p: app.palladium.engine.paint.PathData, color: Int, blur: Double) { counts.merge("shadow", 1, Int::plus) }
                override fun drawImage(image: Any, sx: Double, sy: Double, sw: Double, sh: Double, dx: Double, dy: Double, dw: Double, dh: Double, smooth: Boolean) { counts.merge("image", 1, Int::plus) }
            }
            p.paintTree(tr, cg, opts)
            System.err.println("---- gfx calls in one frame at y=${y.toInt()}: $counts")
            System.err.println("---- at y=${y.toInt()}: paint (no drawing) %.1f ms, hit test %.1f ms".format(pt, ht))
        }
        // PROFILE_IMGS=1: every <img> with what it asks for, what was loaded and the box it got; PROFILE_PNG=<file>: the whole page painted as it stands
        if (System.getenv("PROFILE_IMGS") == "1" && tr != null) {
            var shownN = 0; var total = 0
            for (e in tr.doc.documentElement!!.descendants()) if (e.isHtml("img")) {
                total++
                val u = p.imageChoice(e)?.url
                val st = u?.let { p.images[it] }; val bx = tr.boxes[e]; val cs = tr.styles[e]
                val ok = st is app.palladium.engine.layout.ImageInfo && bx != null && bx.w > 0 && bx.h > 0 && cs?.visibility == "visible" && (cs.opacity > 0)
                if (ok) shownN++
                System.err.println("img ${if (ok) "SHOWN" else "-----"} src=${e.getAttribute("src")?.takeLast(50)} srcset=${e.getAttribute("srcset")?.length ?: "-"} lazy=${e.getAttribute("loading")} -> ${u?.takeLast(60)} ${if (st is app.palladium.engine.layout.ImageInfo) "${st.width.toInt()}x${st.height.toInt()}" else st?.toString()?.take(10) ?: "not requested"} box=${bx?.let { "${it.w.toInt()}x${it.h.toInt()}" }} opacity=${cs?.opacity} vis=${cs?.visibility} display=${cs?.display} class=${e.getAttribute("class")?.takeLast(30)}")
            }
            val drawn = HashMap<String, Int>()
            val cg = object : app.palladium.engine.paint.Gfx by app.palladium.engine.paint.HitGfx(-1.0, -1.0) {
                override fun imageSize(image: Any): Pair<Double, Double>? = (image as? BufferedImage)?.let { it.width.toDouble() to it.height.toDouble() }
                override fun drawImage(image: Any, sx: Double, sy: Double, sw: Double, sh: Double, dx: Double, dy: Double, dw: Double, dh: Double, smooth: Boolean) { drawn.merge("${sw.toInt()}x${sh.toInt()}", 1, Int::plus) }
            }
            p.paintTree(tr, cg, PaintOptions(0.0, 0.0, p.layoutWidth, p.contentHeight))
            System.err.println("---- painted images by size (160x90 is BBC's grey placeholder): $drawn")
            System.err.println("---- images: $shownN of $total <img> would draw; ${p.images.size} URLs requested, ${p.images.values.count { it is app.palladium.engine.layout.ImageInfo }} decoded")
        }
        System.getenv("PROFILE_PNG")?.let { f ->
            val sc = p.initialScale; val hh = minOf(System.getenv("PROFILE_PNG_H")?.toDoubleOrNull() ?: 8000.0, p.contentHeight * sc).toInt().coerceAtLeast(100)   // PROFILE_PNG_H: a shorter picture (a 512 MB heap cannot hold the 8000 px one)
            val im = BufferedImage(dw.toInt(), hh, BufferedImage.TYPE_INT_ARGB); val g2 = im.createGraphics(); val gfx = AwtGfx(g2, im.width, im.height)
            gfx.save(); gfx.concat(sc, 0.0, 0.0, sc, 0.0, 0.0); p.paint(gfx, PaintOptions(0.0, 0.0, p.layoutWidth, hh / sc)); gfx.restore()
            javax.imageio.ImageIO.write(im, "png", java.io.File(f))
        }
        // PROFILE_DOM=<file>: the document as serialized after the load (and the live seconds), with its SHA-1, to compare two engine builds on a replayed page
        // web fonts: wait (bounded) for the ones the last layout asked for and for the relayout they cause, then report what they cost
        run {
            val pg = tab.page; val end = System.currentTimeMillis() + 20000
            // a layout with the fonts that arrived may need others (other characters, other weights): until none are asked for any more
            for (round in 0 until 6) {
                while (pg.fontSet.loading && System.currentTimeMillis() < end) Thread.sleep(20)
                if (pg.fontSet.stats.requests.get() == 0) break
                Thread.sleep(250)
                val v = pg.fontSet.loadVersion.get(); val req = pg.fontSet.stats.requests.get()
                pg.ensureLayout()
                if (pg.fontSet.stats.requests.get() == req && !pg.fontSet.loading && pg.fontSet.loadVersion.get() == v) break
            }
            val st = pg.fontSet.stats
            System.err.println("FONTS requested=${st.requests.get()} loaded=${st.loaded.get()} failed=${st.failed.get()} bytes=${st.bytes.get()} fetchDecodeMs=${st.decodeMs.get()} relayoutNotifies=${st.notifies.get()}")
        }
        // PROFILE_EVAL=<file>: its JavaScript runs in the page after the load (a script element inserted by this thread; console.log shows with PROFILE_LOG=1)
        System.getenv("PROFILE_EVAL")?.let { f -> tab.page.evalHarness(java.io.File(f).readText()); Thread.sleep(1500) }
        // PROFILE_EVAL_FRAME=<path like 0 or 0.1>: the same, in the window of that frame (the n-th iframe of the page, then of that frame...)
        System.getenv("PROFILE_EVAL_FRAME")?.let { path -> val f = System.getenv("PROFILE_EVAL") ?: return@let
            var pg: app.palladium.engine.page.Page? = tab.page
            for (i in path.split('.')) pg = pg?.frames?.get(i.toInt())?.page
            if (pg == null) System.err.println("profile eval: no frame $path") else { pg.evalHarness(java.io.File(f).readText()); Thread.sleep(1500) } }
        // PROFILE_BOX=<class substring | tag=name>: that element and its flat-tree ancestors with display, position and border box (to find what moved)
        System.getenv("PROFILE_BOX")?.let { sel -> val pg = tab.page; val tr = pg.ensureLayout()
            val el = pg.doc.documentElement!!.deepDescendants().filter { e -> if (sel.startsWith("tag=")) e.localName == sel.substring(4) else (e.getAttribute("class") ?: "").contains(sel) }.toList().getOrNull(System.getenv("PROFILE_BOX_INDEX")?.toIntOrNull() ?: 0)   // PROFILE_BOX_INDEX=n: the n-th match
            if (System.getenv("PROFILE_KIDS") == "1" && el != null) for (c in el.flatChildren()) if (c is app.palladium.engine.dom.Element) { val b = tr.boxes[c]; val st = tr.styles[c]; System.err.println("kid <${c.localName}${c.getAttribute("class")?.let { ".$it".take(40) } ?: ""}> display=${st?.display} pos=${st?.position} ${b?.let { "x=%.0f y=%.0f w=%.0f h=%.0f".format(it.x, it.y, it.w, it.h) }}") }
            var n: app.palladium.engine.dom.Node? = el
            while (n != null) { if (n is app.palladium.engine.dom.Element) { val b = tr.boxes[n]; val st = tr.styles[n]; System.err.println("box <${n.localName}${n.getAttribute("class")?.let { ".$it".take(40) } ?: ""}> display=${st?.display} pos=${st?.position} ${b?.let { "x=%.0f y=%.0f w=%.0f h=%.0f".format(it.x, it.y, it.w, it.h) }}") }; n = n.composedParent() } }
        // PROFILE_WIDE=1: elements whose border box ends right of the layout width, outermost first (flat tree, depth shown); to find what forces a page wider than its viewport
        if (System.getenv("PROFILE_WIDE") == "1") { val pg = tab.page; val tr = pg.ensureLayout(); val lw = pg.layoutWidth; var shown = 0
            fun walk(n: app.palladium.engine.dom.Node, d: Int) {
                for (c in n.flatChildren()) if (c is app.palladium.engine.dom.Element) { val b = tr.boxes[c]; val st = tr.styles[c]
                    if (b != null && b.x + b.w > lw + 1 && shown < 60) { shown++; System.err.println("wide ${"  ".repeat(minOf(d, 30))}<${c.localName}${c.getAttribute("class")?.let { ".$it".take(50) } ?: ""}> display=${st?.display} pos=${st?.position} x=%.0f w=%.0f right=%.0f (layout width %.0f)".format(b.x, b.w, b.x + b.w, lw)) }; if (d < 40) walk(c, d + 1) } }
            System.err.println("wide: layout width $lw, scale ${pg.initialScale}, content ${pg.contentHeight}"); walk(pg.doc.documentElement!!, 0) }
        // PROFILE_SHADOWS=1: every shadow host with the start of its shadow tree's markup
        if (System.getenv("PROFILE_SHADOWS") == "1") for (h in tab.page.doc.documentElement!!.deepDescendants()) h.shadow?.let { sr ->
            System.err.println("shadow <${h.localName}> ${sr.mode}: " + sr.children.joinToString("") { app.palladium.engine.js.dom.DomBindings.serialize(it) }.take(System.getenv("PROFILE_SHADOWS_LEN")?.toIntOrNull() ?: 500).replace('\n', ' '))
        }
        System.getenv("PROFILE_DOM")?.let { f ->
            val html = app.palladium.engine.js.dom.DomBindings.serialize(tab.page.doc.documentElement!!)
            java.io.File(f).writeText(html)
            System.err.println("dom: ${html.length} chars, sha1 " + java.security.MessageDigest.getInstance("SHA-1").digest(html.toByteArray()).joinToString("") { "%02x".format(it) }.take(16))
        }
        tab.close()
        System.exit(0)
    }
    @Volatile private var t0 = 0L
    @Volatile private var contentDoc: Any? = null
    @Volatile private var firstFrameDoc: Any? = null
}
