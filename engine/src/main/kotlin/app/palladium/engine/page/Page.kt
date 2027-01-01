package app.palladium.engine.page

import app.palladium.engine.css.*
import app.palladium.engine.dom.*
import app.palladium.engine.font.*
import app.palladium.engine.html.Html
import app.palladium.engine.layout.*
import app.palladium.engine.net.*
import app.palladium.engine.paint.*
import java.util.concurrent.*

/** Platform services the engine needs from its host (Android / desktop). */
interface Platform {
    val measurer: TextMeasurer
    /** Audio and video playback; null where the host cannot play media (the elements then behave as in a browser that decodes nothing). */
    val media: app.palladium.engine.media.MediaPlatform? get() = null
    /** Decode image bytes; handle is passed back to Gfx.drawImage. */
    fun decodeImage(bytes: ByteArray, mime: String): ImageInfo?
    fun log(msg: String) {}
    /** Value of the Accept header for image requests: only formats this platform can decode. */
    val imageAccept: String get() = "image/webp,image/png,image/jpeg,image/gif,image/svg+xml,image/*;q=0.8,*/*;q=0.5"
}

class Page(val platform: Platform, val http: HttpClient, fetchThreads: Int = FETCH_THREADS) : Resources, app.palladium.engine.js.dom.OriginHolder {
    // ------------------------------------------------------------------ frames (see NOTES-iframes.md)
    /** The page this one is a frame of (null for a top-level page). */
    @JvmField @Volatile var parentPage: Page? = null
    /** The browsing context that shows this page when it is a frame. */
    @JvmField @Volatile var frameContext: FrameContext? = null
    /** 0 for a top-level page, the parent's depth + 1 for a frame. */
    @JvmField var frameDepth = 0
    /** The top-level page of this frame tree. */
    val topPage: Page get() = parentPage?.topPage ?: this
    /** What page scripts, layouts and the host's reads of this page hold while they work: the top-level page's own, so a frame tree is one unit (one script thread, one lock). */
    @JvmField var monitor: Any = this
    /** Live dedicated workers in this whole frame tree (counted on the top page): see [WorkerLimits]. */
    internal val workerCount = java.util.concurrent.atomic.AtomicInteger()
    /** The iframes of this page's document and the documents they show. */
    val frames = FrameSet(this)
    /** Frames made so far in this whole frame tree (counted on the top page): past [FrameLimits.MAX_FRAMES] the rest stay blank. */
    internal val frameCount = java.util.concurrent.atomic.AtomicInteger()
    /** Set for a frame whose origin is not what its URL says: the creator's (about:blank, srcdoc) or opaque ("null": sandboxed, data: URLs). */
    @Volatile var originOverride: String? = null
    /** The origin of this document, `scheme://host[:port]` or "null". */
    fun origin(): String = originOverride ?: FrameSet.originOfUrl(url)
    override fun originText(): String = origin()
    /** When the user last tapped or typed in this page or in a frame of it (a tap marks the page it lands in and the pages around it). */
    @Volatile var lastActivationMs = 0L
    fun markActivated() { val now = System.currentTimeMillis(); var p: Page? = this; while (p != null) { p.lastActivationMs = now; p = p.parentPage } }
    fun recentlyActivated(): Boolean = System.currentTimeMillis() - lastActivationMs < ACTIVATION_MS
    /**
     * May this frame take the whole page somewhere else (`target=_top`, `top.location = ...`)? A sandboxed frame needs `allow-top-navigation` (or
     * `allow-top-navigation-by-user-activation` after a tap, [userGesture]); the frames around it count too. A top-level page always may.
     */
    fun mayNavigateTop(userGesture: Boolean): Boolean {
        var p: Page? = this
        while (p != null && p.parentPage != null) {
            val fc = p.frameContext
            if (fc != null && fc.isSandboxed) { val t = fc.sandboxFlags; if ("allow-top-navigation" !in t && !(userGesture && "allow-top-navigation-by-user-activation" in t)) return false }
            p = p.parentPage
        }
        return true
    }
    /** A frame of another origin than the page around it (ads, widgets): its scripts get half the time budget and are never extended, so one cannot hold the shared script thread for long. */
    @JvmField var thirdParty = false
    /** The name of the browsing context this page is shown in (the iframe's `name`), for link and form targets. */
    @JvmField var frameName = ""
    internal fun scriptRunner(): ScriptRunner? = scripts

    /** Gets the existing window realm for an immediate diagnostics sample, without creating one. */
    fun scriptRealmForDiagnostics(): app.palladium.engine.js.Realm? = scripts?.realmIfMade()

    /** The runner of this page, or (a frame whose scripts are off) an inert one made now: another window asked for its `document`. */
    internal fun scriptRunnerOrInert(): ScriptRunner? = scripts ?: inertRunner()
    /** True if the document has an `<iframe>` (its runner is kept even without scripts: windows are made on demand). */
    internal fun hasFrameElements(): Boolean = doc.documentElement?.descendants()?.any { it.isHtml("iframe") } == true

    /** Called on the loading thread as soon as the document is parsed, before its scripts run (a frame announces itself as the shown document here). */
    @JvmField var onParsed: (() -> Unit)? = null
    /** A frame's window as [viewer] sees it, or this page's own global (the top-level window); see [FrameContext]. */
    fun windowFor(viewer: app.palladium.engine.js.Realm?): Any? = frameContext?.windowObject() ?: topWindowContext.let { tc ->
        val g = scripts?.globalObject()
        if (g != null && (viewer == null || viewer.hostPage === this || tc.accessibleFrom(viewer))) g else tc.windowObject()
    }
    private val topWindowContext: TopContext by lazy { TopContext(this) }
    /** The global object of this page's script realm (made on demand), or null if it has none. */
    fun scriptGlobal(): app.palladium.engine.js.JSObject? = scripts?.globalObject() ?: inertRunner()?.globalObject()
    /** A frame whose scripts are off (a sandbox without `allow-scripts`) still has a window with the built-ins (`win.eval`, `win.Function`): a realm that runs no page code, made when another window asks for it. */
    private fun inertRunner(): ScriptRunner? {
        if (frameContext == null || javascriptEnabled || parentPage?.javascriptEnabled != true) return null
        return synchronized(this) { scripts ?: ScriptRunner(this, parentPage?.scripts?.sharedExecutor).also { scripts = it } }
    }
    /** `window.postMessage` aimed at this page's window, called from the realm [from]. */
    fun postMessage(from: app.palladium.engine.js.Realm, data: Any?, targetOrigin: String, transfer: List<Any?>) {
        val sender = from.hostPage as? Page
        val ok = when (targetOrigin) { "*" -> true; "/" -> sender != null && sender.origin() == origin(); else -> FrameSet.normalizeOrigin(targetOrigin) == origin() && origin() != "null" }
        if (MSG_TRACE) platform.log("postMessage: from ${sender?.url?.take(60)} to ${url.take(60)} target '$targetOrigin' ${if (ok) "delivered" else "DROPPED"} data ${try { app.palladium.engine.js.JS.toStringSafe(app.palladium.engine.js.JsonBuiltins.stringify(from, data, app.palladium.engine.js.Undefined, app.palladium.engine.js.Undefined)).take(160) } catch (e: Throwable) { "?" }}")
        if (!ok) return
        scripts?.deliverMessage(from, data, sender?.origin() ?: "null", sender, transfer)
    }
    /** The frame a link or form with this `target` navigates, or null for "the tab" (`_top`, a new window). Called for a page that is itself a frame or has named frames. */
    fun navigationTarget(target: String?): FrameContext? {
        val t = target?.trim().orEmpty()
        return when {
            t.isEmpty() || t.equals("_self", true) -> frameContext
            t.equals("_parent", true) -> parentPage?.frameContext
            t.equals("_top", true) || t.equals("_blank", true) -> null
            else -> topPage.frames.findNamed(t)
        }
    }

    /** The document's URL (what `location` shows); history.pushState and fragment changes update it from the script thread. */
    /** This page's `sessionStorage` (by origin); a tab gives its pages one shared set, so it survives navigation within the tab. `localStorage` is [HttpClient.storage]. */
    var sessionStorage = app.palladium.engine.net.WebStorage()
    @Volatile var url: String = "about:blank"
    /** Identifies this document in a tab's history (entries of one document are traversed without reloading). */
    val id = nextId.incrementAndGet()
    /** A page script asked to load [url] (location.href, assign, replace, reload); [replace]: no new history entry. Script thread. */
    var onNavigate: ((url: String, replace: Boolean) -> Unit)? = null
    /** A page script changed the URL without loading (pushState/replaceState; [fragment]: a fragment change, scroll to it). Script thread. */
    var onUrlChange: ((url: String, replace: Boolean, stateJson: String?, fragment: Boolean) -> Unit)? = null
    /** A page script submitted a form (`form.submit()`, `requestSubmit()` after its `submit` event) or clicked a control with `click()` whose default action is a navigation or a submit. Script thread. */
    var onSubmit: ((form: Element, submitter: Element?) -> Unit)? = null
    var onActivate: ((Node) -> Unit)? = null
    /** history.back/forward/go(n) from a page script. Script thread. */
    var onHistoryGo: ((Int) -> Unit)? = null
    /** The URL changed within this document: the base for relative links follows unless a `<base>` set its own. */
    fun changeUrl(u: String) { val old = url; url = u; if (doc.url == old) doc.url = u }
    /** The tab traversed to another history entry of this document: scripts get popstate (and hashchange). */
    fun historyTraversed(u: String, stateJson: String?) { val old = url; changeUrl(u); scripts?.traversed(old, u, stateJson) }
    /** The user followed a link to a fragment of this document. */
    fun fragmentNavigated(u: String) { val old = url; changeUrl(u); scripts?.fragmentNavigated(old, u) }
    /** `document.referrer`: the URL of the page that linked here, as far as the referrer policy lets it be seen. */
    var referrer: String = ""
    /** The Referrer-Policy of this document (the response header, then `<meta name=referrer>`); "" is the default, strict-origin-when-cross-origin. */
    var referrerPolicy: String = ""
    var doc: Document = Html.parse("", "about:blank").also { it.owner = this }
        set(v) { field = v; v.owner = this }
    var title: String = ""
    val sheets = ArrayList<Pair<Stylesheet, String>>()      // author sheets in document order (sheet, media)
    val images = ConcurrentHashMap<String, Any>()          // url -> ImageInfo or MISSING
    val svgDocs = ConcurrentHashMap<String, Any>()
    @Volatile var tree: RenderTree? = null
    var layoutWidth = 980.0; var layoutHeight = 1600.0
    private data class Viewport(val width: Double, val height: Double)
    @Volatile private var viewport = Viewport(400.0, 800.0)
    private val viewportLock = Any()
    /** The screen in CSS px; a change (rotation, desktop mode) reaches scripts as `resize` and media query `change` events. */
    var deviceWidth: Double
        get() = viewport.width
        set(v) { updateViewport(width = v) }
    var deviceHeight: Double
        get() = viewport.height
        set(v) { updateViewport(height = v) }

    /** Set both dimensions at once. This never waits for layout or a script holding the page monitor. */
    internal fun updateViewport(width: Double? = null, height: Double? = null) {
        synchronized(viewportLock) {
            val old = viewport
            val w = width?.takeIf { changedPx(old.width, it) } ?: old.width
            val h = height?.takeIf { changedPx(old.height, it) } ?: old.height
            if (w == old.width && h == old.height) return
            viewport = Viewport(w, h)
            dirty = true
        }
        scripts?.layoutBridge?.environmentChanged()
    }
    var initialScale = 1.0
    var darkMode = false
        set(v) { if (field != v) { field = v; scripts?.layoutBridge?.environmentChanged() } }
    /** Screen pixels per CSS pixel: what media queries' `resolution` and `devicePixelRatio` report. */
    var devicePixelRatio = 2.0
    /** Page scroll in CSS px, kept up to date by the host (Tab.lastScrollX/Y); changes reach scripts as `scroll` events. */
    @Volatile var scrollX = 0.0
        set(v) { if (field != v) { field = v; scripts?.layoutBridge?.scrolled() } }
    @Volatile var scrollY = 0.0
        set(v) { if (field != v) { field = v; scripts?.layoutBridge?.scrolled() } }
    /** The host scrolled an overflow box [e] (a finger on an inner scroller): scripts get its `scroll` event. */
    fun boxScrolled(e: Element) { scripts?.layoutBridge?.boxScrolled(e) }
    /** A script asked to scroll the page (x, y): the host moves its view. */
    var onScrollRequest: ((Double, Double) -> Unit)? = null
    /** The document's [Document.renderVersion] the current [tree] was built from. */
    @Volatile var layoutDocVersion = -1
    /** Layouts that page scripts' geometry reads had to build themselves (diagnostic). */
    val scriptLayouts: Int get() = scripts?.layoutBridge?.layouts ?: 0
    /** Parsed linked stylesheets by absolute URL, so scripts' layouts and the final collection don't fetch twice. */
    val cssCache = ConcurrentHashMap<String, Stylesheet>()
    private val cssFetches = ConcurrentHashMap<String, Future<Stylesheet>>()   // in flight or done: a sheet still loading is waited for, not fetched again
    var onInvalidate: (() -> Unit)? = null
    /** The picture changed but not the layout (a video frame, the controls): draw again without laying out. */
    var onRepaint: (() -> Unit)? = null
    /** Asks the host to draw this page again; a frame asks its parent (the frame is painted inside it). Any thread. */
    fun requestRepaint() { val p = parentPage; if (p != null) p.requestRepaint() else (onRepaint ?: onInvalidate)?.invoke() }
    private var mediaManager: app.palladium.engine.media.MediaManager? = null
    /** This page's audio and video (made on first use), or null if the platform has none. */
    fun media(): app.palladium.engine.media.MediaManager? {
        mediaManager?.let { return it }
        val mp = platform.media ?: return null
        synchronized(this) { if (mediaManager == null && !retiredMedia) mediaManager = app.palladium.engine.media.MediaManager(this, mp); return mediaManager }
    }
    @Volatile private var retiredMedia = false
    /** The media manager if one exists (never makes one). */
    internal fun mediaIfAny(): app.palladium.engine.media.MediaManager? = mediaManager
    private fun releaseMedia(why: String) { retiredMedia = true; mediaManager?.releaseAll(why); mediaManager = null }
    @Volatile var dirty = true
    /** Where the load spent its time (the `load:` log line). */
    val timing = LoadTiming()
    /** Live pages: the load's scripts ran [done] of [total] scripts known so far (script thread). */
    var onScriptProgress: ((done: Int, total: Int) -> Unit)? = null
    /**
     * Live pages: called on the loading thread once the DOM is parsed and styled, just before the page's scripts run, so the host can
     * show it while they run (as browsers do with slow scripts); for a page without scripts, before waiting for its images if some
     * are still loading. Not called when there is nothing to wait for.
     */
    var onBeforeScripts: (() -> Unit)? = null
    /** Set while the load's scripts run: an image arriving then doesn't ask for a relayout of a page shown early (the load ends with one). */
    @Volatile private var inLoad = false
    /** Run page scripts after parsing (experimental: DOM + timers only; no events or fetch yet). */
    var javascriptEnabled = false
    /** Longest a single script may run before it is aborted (timer and event callbacks get half). */
    var scriptBudgetMs = scaledMs(defaultScriptBudgetMs)
    /** Longest the page's initial scripts may take all together; whatever still runs then is stopped. */
    var scriptTimeoutMs = scaledMs(15000L)
    /** Real-time timers: set by a browser tab, which calls [startTimers] once the page is on screen. A bare Page keeps the deterministic virtual clock. */
    var liveScripts = false
    /** Scripts that page scripts insert, per page, and their total size (chars): past either, the rest get `error` and don't run. */
    var maxInsertedScripts = 300
    var maxInsertedScriptBytes = 24L * 1024 * 1024
    /** How far (in virtual ms) a page without [liveScripts] runs its timers after loading. */
    var virtualTimerMs = 3000L
    @Volatile private var scripts: ScriptRunner? = null
    /** Tests: called on the script thread with the page's realm once its APIs are installed, before the first script runs. */
    internal var onRealmCreated: ((app.palladium.engine.js.Realm) -> Unit)? = null
    /** Harness only (`PROFILE_EVAL`): run [code] in the page's realm. */
    fun evalHarness(code: String) { scripts?.evalHarness(code) }
    /** True once the host called [startTimers]: frames that load later start theirs when they are shown. */
    @Volatile internal var timersStarted = false
    @Volatile internal var scriptsVisible = true
    fun startTimers() { timersStarted = true; if (liveScripts) scripts?.startLive(); frames.forEachPage { it.startTimers() } }
    /** Timers and animation frames wait while the page isn't visible. */
    fun setScriptsVisible(v: Boolean) { scriptsVisible = v; scripts?.setVisible(v); if (!v) mediaManager?.pauseAll(); frames.forEachPage { it.setScriptsVisible(v) } }
    /** Stops this page's scripts for good (timers, frames, whatever is running); the page stays as it is. The scripts of its frames stop too. */
    fun stopScripts() { scripts?.shutdown("stopScripts()"); frames.forEachPage { it.stopScripts() } }
    /** True while scripts still have timers or animation frames pending. */
    val scriptsBusy: Boolean get() = scripts?.busy == true || frames.anyPage { it.scriptsBusy }
    /** Called by the script runner (off the UI thread) after scripts changed the DOM ([relayout]) or only scrolled a box. */
    internal fun scriptsChanged(relayout: Boolean) { if (relayout) dirty = true; onInvalidate?.invoke() }
    /** Let page scripts handle a click first and wait for them; true if they called preventDefault. Not for a UI thread: see [dispatchClickAsync]. */
    fun dispatchClick(node: Node?): Boolean = scripts?.dispatchClick(node) ?: false
    /** Let page scripts handle a click without waiting: [done] (prevented) comes later, from another thread (at once if the page has no scripts). */
    fun dispatchClickAsync(node: Node?, note: ((String) -> Unit)? = null, done: (Boolean) -> Unit) { scripts?.dispatchClickAsync(node, note, done) ?: run { note?.invoke("none (no scripts)"); done(false) } }
    /** Feed the page an input of the host and wait for its handlers (see [ScriptRunner.dispatchAsync]); [body] runs on the script thread and returns true for preventDefault. */
    fun dispatchAsync(label: String, hasTarget: Boolean, note: ((String) -> Unit)? = null, done: (Boolean) -> Unit, queueMs: Long = ScriptRunner.CLICK_QUEUE_MS, body: (app.palladium.engine.js.dom.DomBindings.Host) -> Boolean) { scripts?.dispatchAsync(label, hasTarget, note, done, queueMs, body) ?: run { note?.invoke("none (no scripts)"); done(false) } }
    private val poolThreads = java.util.concurrent.ConcurrentHashMap.newKeySet<Thread>()
    private val pool: ExecutorService = Executors.newFixedThreadPool(fetchThreads) { r -> Memory.guard(Thread(r, "palladium-fetch")).also { it.isDaemon = true; poolThreads.add(it) } }
    private object MISSING

    // ------------------------------------------------------------------ web fonts
    /** The page's `@font-face` faces and their loading (NOTES-fonts.md). */
    val fontSet = WebFontSet(object : WebFontSet.Host {
        override fun fetch(url: String): ByteArray = fetchFont(url)
        override fun resolveUrl(url: String): String = if (url.startsWith("data:")) url else UrlUtil.resolve(doc.url, url)
        override fun submit(task: Runnable): Boolean = try { pool.submit { fetchingNow { task.run() } }; true } catch (e: RejectedExecutionException) { false }
        override fun later(ms: Long, task: Runnable): Boolean = try { fontTimer().schedule(task, ms, TimeUnit.MILLISECONDS); true } catch (e: RejectedExecutionException) { false }
        override fun register(id: Long, sfnt: ByteArray): Boolean = platform.measurer.registerFont(id, sfnt)
        override fun unregister(id: Long) = platform.measurer.unregisterFont(id)
        override fun hasLocal(name: String): Boolean = platform.measurer.hasLocalFont(name)
        override fun changed() { dirty = true; onInvalidate?.invoke() }
        override fun isCancel(e: Throwable): Boolean = this@Page.isCancel(e)
        override fun log(msg: String) = platform.log(msg)
    })
    /** What layout, paint and hit tests measure text with: the platform's measurer plus this page's web fonts. */
    val measurer: TextMeasurer = WebFontMeasurer(platform.measurer, fontSet)
    init { fontSet.enabled = webFontsDefault }
    /**
     * Tells the font set about the `@font-face` rules of the page's style sheets now (a layout does it too, from the style pass), for scripts that ask
     * `document.fonts` before any layout has run. Media and `@supports` conditions are evaluated as the cascade does.
     */
    internal fun syncFontRules() {
        val out = ArrayList<FontFaceRule>(); val e = env()
        fun walk(rules: List<Rule>) { for (r in rules) when (r) {
            is FontFaceRule -> out.add(r)
            is MediaRule -> if (MediaEval.matches(r.query, e)) walk(r.rules)
            is SupportsRule -> if (StyleEngine.supportsCondition(r.cond)) walk(r.rules)
            is LayerRule -> walk(r.rules)
            else -> {}
        } }
        val snapshot = synchronized(monitor) { ArrayList(sheets) }
        for ((sh, media) in snapshot) if (media.isBlank() || MediaEval.matches(media, e)) walk(sh.rules)
        fontSet.update(out)
    }
    private var fontTimerPool: java.util.concurrent.ScheduledThreadPoolExecutor? = null
    private fun fontTimer(): java.util.concurrent.ScheduledExecutorService = synchronized(monitor) { fontTimerPool ?: java.util.concurrent.ScheduledThreadPoolExecutor(1) { r -> Memory.guard(Thread(r, "palladium-fonts")).also { it.isDaemon = true } }.also { it.removeOnCancelPolicy = true; fontTimerPool = it } }
    private fun originOf(u: String): String = try { java.net.URI(u).let { if (it.host != null) "${it.scheme}://${it.rawAuthority}" else "null" } } catch (e: Exception) { "null" }
    /**
     * A font file: fetched through the page's HTTP client (and its cache) like a stylesheet, but with a browser's CORS mode for fonts: a
     * cross-origin request carries `Origin` and no cookies, and the response needs a matching `Access-Control-Allow-Origin`
     * (stylesheets, which browsers fetch no-cors, are not checked). Not simulated: preflights (fonts never need one).
     */
    private fun fetchFont(abs: String): ByteArray {
        val docOrigin = originOf(doc.url)
        val cross = !abs.startsWith("data:", true) && originOf(abs) != docOrigin
        val r = http.fetch(Request(abs, headers = if (cross) mapOf("Accept" to "*/*", "Origin" to docOrigin) else mapOf("Accept" to "*/*"), referrer = url, credentials = !cross, mode = "cors", destination = "font", referrerPolicy = referrerPolicy))
        if (!r.ok) throw java.io.IOException("HTTP ${r.status}")
        if (cross) { val acao = r.header("access-control-allow-origin"); if (acao != "*" && acao != docOrigin) throw java.io.IOException("blocked by CORS policy: no matching Access-Control-Allow-Origin (page origin $docOrigin)") }
        if (r.body.size > FontFormats.MAX_FILE_BYTES) throw java.io.IOException("font file too large (${r.body.size} bytes)")
        return r.body
    }

    /** Run [task] on the page's fetch pool (script fetches); refused once the page is shut down. */
    internal fun <T> submitFetch(task: () -> T): Future<T> = pool.submit<T> { task() }

    // ------------------------------------------------------------------ loading
    fun load(target: String, method: String = "GET", body: ByteArray? = null, contentType: String? = null, referrer: String? = null): Response {
        val headers = HashMap<String, String>()
        if (contentType != null) headers["Content-Type"] = contentType
        this.referrer = RequestPolicy.referer(referrer, target) ?: ""
        val t0 = System.nanoTime()
        val resp = http.fetch(Request(target, method, headers, body, referrer, mode = "navigate", destination = "document"))
        timing.netMs = (System.nanoTime() - t0) / 1_000_000
        loadResponse(resp)
        return resp
    }

    fun loadResponse(resp: Response) {
        url = resp.url
        referrerPolicy = RequestPolicy.parsePolicy(resp.header("referrer-policy"))
        val mt = resp.mimeType
        val html = when {
            mt.startsWith("image/") -> "<!doctype html><html><head><meta name=viewport content='width=device-width'><title>${resp.url.substringAfterLast('/')}</title></head><body style='margin:0;background:#0e0e0e;display:flex;align-items:center;justify-content:center;min-height:100vh'><img src=\"${resp.url}\" style='max-width:100%'></body></html>"
            mt == "text/plain" || mt == "application/json" || mt.endsWith("javascript") || mt == "text/css" -> "<!doctype html><html><head><meta name=viewport content='width=device-width'></head><body><pre style='white-space:pre-wrap;word-wrap:break-word'>" + escape(resp.text()) + "</pre></body></html>"
            else -> resp.text()
        }
        loadHtml(html, resp.url)
    }

    fun loadHtml(html: String, baseUrl: String) {
        url = baseUrl
        cssCache.clear(); cssFetches.clear(); cssFailed.clear()
        preloadStylesheets(html, baseUrl)
        val t0 = System.nanoTime()
        doc = timing.allocating(timing.parseBytes) { Html.parse(html, baseUrl, scripting = javascriptEnabled) }
        timing.parseMs = (System.nanoTime() - t0) / 1_000_000
        afterParse()
    }

    /** Called after the DOM exists: fetch stylesheets and images, compute viewport. */
    fun afterParse() {
        doc.head?.childElements?.lastOrNull { it.isHtml("meta") && it.getAttribute("name")?.lowercase() == "referrer" }?.getAttribute("content")?.let { c -> RequestPolicy.parsePolicy(c).takeIf { it.isNotEmpty() }?.let { referrerPolicy = it } }
        baseHref()?.let { doc.url = UrlUtil.resolve(url, it) }
        scripts?.shutdown(); scripts = null; shown.set(false); sheetsReady = false
        onParsed?.let { onParsed = null; it() }
        if (javascriptEnabled) {
            // scripts that measure the page must see it styled: fetch the stylesheets first, like a browser that holds scripts back for pending CSS
            val hasScripts = doc.documentElement?.let { r -> (sequenceOf(r) + r.descendants()).any { it.isHtml("script") } } == true
            // assigned before running, so shutdown() can reach scripts that are still loading
            val sr = ScriptRunner(this, parentPage?.scripts?.sharedExecutor); scripts = sr
            if (!scriptsVisible) sr.setVisible(false)
            frames.start()   // the document's iframes start loading while its own scripts run
            // scripts and images download while styles load. The page is shown once its render-blocking scripts (classic ones in
            // <head>, such as the one that sets a `client-js` class its CSS depends on) have run, as browsers do, but at the latest
            // RENDER_BLOCKING_WAIT_MS after its styles are in; the other scripts run on the shown page
            if (hasScripts) {
                sr.prefetch(); collectStylesheets(); startImages(); title = titleText()
                sr.onRenderBlockingDone = { showNow() }
                if (onBeforeScripts != null) Thread({ try { Thread.sleep(scaledMs(RENDER_BLOCKING_WAIT_MS)); showNow() } catch (e: InterruptedException) {} catch (e: OutOfMemoryError) { Memory.outOfMemory(this, "the first showing") } }, "palladium-show").also { it.isDaemon = true; Profiler.watch(it) }.start()
            }
            inLoad = true
            try { sr.run(scriptTimeoutMs) } finally { inLoad = false }
            if (hasScripts) showNow()
        } else { platform.log("scripts: off"); frames.start() }   // so a log without script lines still says why
        title = titleText()
        collectStylesheets()
        sheetsSeenVersion = doc.version; sheetsReady = true
        val t0 = System.nanoTime()
        // a page whose images are still on their way is shown now; they appear as they arrive and the load ends with a layout
        if (startImages().any { !it.isDone }) showNow()
        inLoad = true
        try { prefetchImages() } finally { inLoad = false }
        frames.awaitLoaded(if (liveScripts) scaledMs(FRAME_WAIT_MS) else scriptTimeoutMs)
        timing.imagesMs = (System.nanoTime() - t0) / 1_000_000
        dirty = true
    }
    /** [onBeforeScripts] was called for this load (from the loading thread, the script thread or the render-blocking timer). */
    private val shown = java.util.concurrent.atomic.AtomicBoolean()
    private fun showNow() { if (shown.compareAndSet(false, true)) { title = titleText(); onBeforeScripts?.invoke() } }
    private fun titleText() = doc.getElementsByTagName("title").firstOrNull()?.textContent?.trim()?.let { Scan.collapseWs(it) } ?: ""

    private fun baseHref(): String? = doc.head?.childElements?.firstOrNull { it.isHtml("base") && it.hasAttribute("href") }?.getAttribute("href")

    fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    /**
     * Gather <style> and <link rel=stylesheet> in document order; linked sheets are fetched in parallel. Waits at most
     * [CSS_WAIT_MS] in all (a sheet still loading then is left out) and stops waiting if the loading thread is interrupted.
     */
    fun collectStylesheets() {
        val out = ArrayList<Pair<Stylesheet, String>>()
        if (javascriptEnabled) out.add(parsedStyle(PageLayout.NOSCRIPT) to "")   // <noscript> is inert when scripting is on
        val root = doc.documentElement ?: return
        val entries = ArrayList<Pair<Future<Stylesheet>, String>>()   // (sheet, media)
        for (e in sequenceOf(root) + root.descendants()) {
            if (e.isHtml("style")) {
                entries.add(CompletableFuture.completedFuture(parsedStyle(e.textContent)) to (e.getAttribute("media") ?: ""))
            } else if (e.isHtml("link")) {
                val rel = (e.getAttribute("rel") ?: "").lowercase().let { Scan.splitWs(it) }
                if ("stylesheet" !in rel || "alternate" in rel) continue
                if (e.hasAttribute("disabled")) continue
                val href = e.getAttribute("href") ?: continue
                val abs = UrlUtil.resolve(doc.url, href.trim())
                // a failed fetch is remembered as an empty sheet, not retried
                val f = try { cssFetches.computeIfAbsent(abs) { pool.submit<Stylesheet> { fetchCssOrEmpty(abs).also { cssCache[abs] = it } } } }
                    catch (e: RejectedExecutionException) { continue }   // page shut down
                entries.add(f to (e.getAttribute("media") ?: ""))
            }
        }
        for (a in adoptedDocSheets()) entries.add(CompletableFuture.completedFuture(a.first) to a.second)
        val start = System.nanoTime()
        val deadline = start + scaledMs(CSS_WAIT_MS) * 1_000_000
        try { waitSheets(entries, out, deadline) } finally { timing.stylesMs += (System.nanoTime() - start) / 1_000_000 }
        synchronized(monitor) { sheets.clear(); sheets.addAll(out); sheetsVersion++ }   // swapped in one go: a script's forced layout never sees a half-filled list
        platform.log("styles: ${entries.size} sheets requested, ${sheets.size} loaded, ${sheets.sumOf { it.first.rules.size }} rules")
    }
    private fun waitSheets(entries: List<Pair<Future<Stylesheet>, String>>, out: ArrayList<Pair<Stylesheet, String>>, deadline: Long) {
        for ((f, media) in entries) try { out.add(f.get(maxOf(1L, (deadline - System.nanoTime()) / 1_000_000), TimeUnit.MILLISECONDS) to media) }
            catch (e: InterruptedException) { Thread.currentThread().interrupt(); break }
            catch (e: Exception) { if (!isCancel(e)) platform.log("css: $e") }
    }

    /** The sheet at [abs], or an empty one if it can't be had (the failure is remembered for [sheetState]); tells [onSheetSettled] either way. */
    private fun fetchCssOrEmpty(abs: String): Stylesheet {
        val s = fetchCss(abs, 0)
        if (s == null) cssFailed.add(abs)
        val out = s ?: Stylesheet(emptyList())
        cssCache[abs] = out
        onSheetSettled?.invoke(abs)
        return out
    }
    private val cssFailed = ConcurrentHashMap.newKeySet<String>()
    /** 1 loaded, 2 failed, 0 not asked for yet or still on its way. */
    fun sheetState(abs: String): Int = if (abs in cssFailed) 2 else if (cssCache.containsKey(abs)) 1 else 0
    /** A linked stylesheet settled (loaded or failed): the script runner fires `load`/`error` on the `<link>`s that scripts added and waited for it. */
    @Volatile var onSheetSettled: ((String) -> Unit)? = null
    /** Start fetching the stylesheet at [abs] unless it is on its way or done (a `<link>` a script added: its `load` event waits for this). */
    fun requestSheet(abs: String) {
        try { cssFetches.computeIfAbsent(abs) { pool.submit<Stylesheet> { fetchCssOrEmpty(abs).also { sheetsSeenVersion = -1; dirty = true; onInvalidate?.invoke() } } } } catch (e: RejectedExecutionException) {}
    }

    private fun fetchCss(abs: String, depth: Int): Stylesheet? = fetchingNow { fetchCssNow(abs, depth) }
    private fun fetchCssNow(abs: String, depth: Int): Stylesheet? {
        return try {
            val r = http.fetch(Request(abs, headers = mapOf("Accept" to "text/css,*/*;q=0.1"), referrer = url, mode = "no-cors", destination = "style", referrerPolicy = referrerPolicy))
            if (!r.ok) { platform.log("css $abs: HTTP ${r.status}"); return null }
            val text = Charsets.decode(r.body, r.contentType.ifEmpty { "text/css" })
            val sheet = timing.allocating(timing.cssBytes) { CssParser.parse(text) }
            // inline @import
            val rules = ArrayList<Rule>()
            for (rule in sheet.rules) {
                if (rule is ImportRule && depth < 4) {
                    val imp = fetchCss(UrlUtil.resolve(r.url, rule.url), depth + 1)
                    if (imp != null) { if (rule.media.isBlank()) rules.addAll(imp.rules) else rules.add(MediaRule(rule.media, imp.rules)) }
                } else rules.add(resolveUrls(rule, r.url))
            }
            Stylesheet(rules)
        } catch (e: Exception) { if (isCancel(e)) { noteCancelled("styles"); null } else { platform.log("css fetch $abs: $e"); null } }
    }

    /**
     * Start downloading the stylesheets linked in [html] before it is parsed (a parse can take a second on a phone): a quick scan
     * of `<link rel=stylesheet href>` in the source. [collectStylesheets] then finds them in [cssFetches]; a document with a
     * `<base>` is left to it, as is any link the scan reads differently from the parser (that costs one extra request at most).
     */
    private fun preloadStylesheets(html: String, baseUrl: String) {
        val head = html.substring(0, minOf(html.length, 300_000))
        if (BASE_TAG.containsMatchIn(head)) return
        for (m in LINK_TAG.findAll(head)) {
            val tag = m.value
            val rel = ATTR_REL.find(tag)?.let { it.groupValues[1].ifEmpty { it.groupValues[2] }.ifEmpty { it.groupValues[3] } }?.lowercase()?.let { Scan.splitWs(it) } ?: continue
            if ("stylesheet" !in rel || "alternate" in rel || DISABLED_ATTR.containsMatchIn(tag)) continue
            val href = ATTR_HREF.find(tag)?.let { it.groupValues[1].ifEmpty { it.groupValues[2] }.ifEmpty { it.groupValues[3] } }?.replace("&amp;", "&")?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val abs = UrlUtil.resolve(baseUrl, href)
            try { cssFetches.computeIfAbsent(abs) { pool.submit<Stylesheet> { fetchCssOrEmpty(abs).also { cssCache[abs] = it } } } } catch (e: RejectedExecutionException) { return }
        }
    }

    /** Rewrite relative url() references in declarations to absolute ones (sheet base differs from document). */
    private fun resolveUrls(r: Rule, base: String): Rule = when (r) {
        is StyleRule -> if (r.decls.none { it.value.contains("url(") }) r else StyleRule(r.selectors, r.decls.map { d -> if (d.value.contains("url(")) Declaration(d.prop, absolutizeUrls(d.value, base), d.important) else d }, r.order)
        is MediaRule -> MediaRule(r.query, r.rules.map { resolveUrls(it, base) })
        is SupportsRule -> SupportsRule(r.cond, r.rules.map { resolveUrls(it, base) })
        is LayerRule -> LayerRule(r.name, r.rules.map { resolveUrls(it, base) })
        is FontFaceRule -> FontFaceRule(r.decls.map { d -> Declaration(d.prop, absolutizeUrls(d.value, base), d.important) })
        else -> r
    }
    private fun absolutizeUrls(v: String, base: String): String = CSS_URL.replace(v) { m ->
        val u = m.groupValues[2]
        if (u.startsWith("data:") || u.startsWith("#")) m.value else "url(\"" + UrlUtil.resolve(base, u) + "\")"
    }

    /** `<img>` downloads started or done, by URL: each image is fetched once however often it is asked for. */
    private val imageFetches = ConcurrentHashMap<String, Future<*>>()
    private val imageBytes = java.util.concurrent.atomic.AtomicLong(); private val imagesDropped = java.util.concurrent.atomic.AtomicInteger()

    /**
     * Start downloading the document's `<img>` sources on the pool (document order, so roughly the first screen first) and return
     * their futures; doesn't wait.
     */
    fun startImages(): List<Future<*>> {
        val urls = LinkedHashSet<String>()
        val root = doc.documentElement ?: return emptyList()
        for (e in root.descendants()) {
            if (e.isHtml("img")) imageChoice(e)?.let { urls.add(it.url) }
            else if (e.isHtml("input") && e.getAttribute("type")?.lowercase() == "image") e.getAttribute("src")?.trim()?.takeIf { it.isNotEmpty() }?.let { urls.add(UrlUtil.resolve(doc.url, it)) }
        }
        val out = ArrayList<Future<*>>()
        for (u in urls) {
            if (out.size >= 150) break
            val cur = images[u]
            if (cur is ImageInfo || cur === MISSING) continue
            requestImage(u)?.let { out.add(it) } ?: break
        }
        return out
    }

    /** Fetch <img> sources in parallel so layout has intrinsic sizes; waits at most [timeoutMs]. */
    fun prefetchImages(timeoutMs: Long = 15000) {
        val futures = startImages()
        val deadline = System.currentTimeMillis() + timeoutMs
        for (f in futures) try { f.get(maxOf(1, deadline - System.currentTimeMillis()), TimeUnit.MILLISECONDS) } catch (e: InterruptedException) { Thread.currentThread().interrupt(); break } catch (e: Exception) {}
    }

    /** Start fetching the image at [u] unless it is on its way or done; the future of its download (null once the page is shut down). */
    fun requestImage(u: String): Future<*>? =
        try { imageFetches.computeIfAbsent(u) { pool.submit { loadImage(u) } } } catch (e: RejectedExecutionException) { null }   // page shut down

    /** An image settled (decoded, or failed for good): the script runner fires `load`/`error` on the `<img>`s that waited for it. */
    @Volatile var onImageSettled: ((String) -> Unit)? = null
    /** 1 decoded, 2 failed, 0 not asked for yet or still on its way. */
    fun imageState(u: String): Int = when (images[u]) { is ImageInfo -> 1; MISSING -> 2; else -> 0 }

    private val choices = java.util.IdentityHashMap<Element, ImageChoice?>()
    private var choicesVersion = -1
    private var choicesKey = ""
    /**
     * What this `<img>` shows now: the choice HTML's source selection makes ([ImageSelect]) for this viewport and pixel ratio. Kept per
     * element until the DOM or the viewport changes, since layout asks for every image on every pass.
     */
    override fun imageChoice(img: Element, baseUrl: String): ImageChoice? = synchronized(monitor) {
        val key = "$layoutWidth/$layoutHeight/$devicePixelRatio/$baseUrl"
        if (choicesVersion != doc.version || choicesKey != key) { choices.clear(); choicesVersion = doc.version; choicesKey = key }
        if (choices.containsKey(img)) choices[img]
        else {
            val env = Env(layoutWidth, layoutHeight, darkMode, devicePixelRatio, 16.0, deviceWidth, deviceHeight, javascriptEnabled)
            val c = ImageSelect.choose(img, ImageSelect.Context(env, baseUrl, imageTypes))
            choices[img] = c
            c
        }
    }
    fun imageChoice(img: Element): ImageChoice? = imageChoice(img, doc.url)
    private val imageTypes by lazy { ImageSelect.typesOf(platform.imageAccept) }

    fun loadImage(u: String): ImageInfo? {
        val cur = images[u]
        if (cur is ImageInfo) return cur
        if (cur === MISSING) return null
        val r = fetchingNow { loadImageNow(u) }
        if (imageState(u) != 0) onImageSettled?.invoke(u)
        return r
    }
    private fun loadImageNow(u: String): ImageInfo? {
        return try {
            val r = http.fetch(Request(u, headers = mapOf("Accept" to platform.imageAccept), referrer = url, mode = "no-cors", destination = "image", referrerPolicy = referrerPolicy))
            val mime = r.mimeType.ifEmpty { guessMime(u) }
            if (mime.contains("svg") || u.lowercase().substringBefore('?').endsWith(".svg") || r.body.take(256).toByteArray().toString(kotlin.text.Charsets.UTF_8).trimStart().let { it.startsWith("<svg") || it.startsWith("<?xml") && it.contains("<svg") }) {
                val svgDoc = Html.parse(Charsets.decode(r.body, "text/xml"), u)
                val svg = svgDoc.documentElement?.descendants()?.firstOrNull { it.localName == "svg" }
                if (svg != null) {
                    svgDocs[u] = svg
                    val vb = svg.getAttribute("viewbox")?.trim()?.let { Scan.splitWsComma(it) }?.mapNotNull { it.toDoubleFast() }
                    val w = svg.getAttribute("width")?.let { Scan.leadingNumber(it)?.toDoubleFast() } ?: vb?.getOrNull(2) ?: 300.0
                    val h = svg.getAttribute("height")?.let { Scan.leadingNumber(it)?.toDoubleFast() } ?: vb?.getOrNull(3) ?: 150.0
                    val info = ImageInfo(w, h, svg); images[u] = info; return info
                }
            }
            var info = if (r.ok) platform.decodeImage(r.body, mime) else null
            var overBudget = false
            if (info != null && info.handle !is Element) {
                // decoded pixels (the app keeps at most 1280 px on the long side, 4 bytes each) are bounded per page
                val k = minOf(1.0, 1280.0 / maxOf(info.width, info.height, 1.0))
                if (imageBytes.addAndGet((info.width * k * info.height * k * 4).toLong()) > MAX_IMAGE_BYTES) { if (imagesDropped.getAndIncrement() == 0) platform.log("images: this page's decoded images pass ${MAX_IMAGE_BYTES shr 20} MB, the rest are not shown"); info = null; overBudget = true }
            }
            if (info == null && !overBudget) platform.log("image ${u.take(120)}: ${if (r.ok) "decode failed (${decodeDetail(r, mime)})" else "HTTP ${r.status}"}")
            images[u] = info ?: MISSING
            if (info != null && inLoad && shown.get()) onInvalidate?.invoke()   // a page shown early draws it now (its box keeps its size until the load's final layout)
            info
        } catch (e: Exception) {
            if (isCancel(e)) { noteCancelled("images"); if (e is InterruptedException) Thread.currentThread().interrupt(); return null }   // not MISSING: nothing was learned about the image
            platform.log("image ${u.take(120)}: ${e.javaClass.simpleName} ${e.message}"); images[u] = MISSING; null
        } catch (e: OutOfMemoryError) {
            Memory.outOfMemory(this, "an image decode"); images[u] = MISSING; null
        }
    }
    /** What a failed decode had in hand, so a log line tells bad bytes from a decoder problem. */
    private fun decodeDetail(r: Response, mime: String) = "$mime, ${r.body.size} bytes received, Content-Length ${r.header("content-length") ?: "-"}, " +
        "Content-Encoding ${r.header("content-encoding") ?: "-"}, first bytes ${r.body.take(12).joinToString(" ") { "%02x".format(it) }}"
    private fun guessMime(u: String) = when (u.substringBefore('?').substringAfterLast('.').lowercase()) { "png" -> "image/png"; "jpg", "jpeg" -> "image/jpeg"; "gif" -> "image/gif"; "webp" -> "image/webp"; "svg" -> "image/svg+xml"; else -> "" }

    // ------------------------------------------------------------------ Resources / PaintHost
    override fun videoSize(e: Element): Pair<Double, Double>? = mediaManager?.stateFor(e, false)?.let { if (it.videoWidth > 0 && it.videoHeight > 0) it.videoWidth.toDouble() to it.videoHeight.toDouble() else null }
    override fun image(url: String): ImageInfo? {
        val v = images[url]
        if (v !is ImageInfo && Thread.currentThread() === layoutThread) layoutMisses.putIfAbsent(url, NO_GUESS)
        if (v == null) { try { imageFetches.computeIfAbsent(url) { pool.submit { if (loadImage(url) != null && !inLoad) { dirty = true; onInvalidate?.invoke() } } } } catch (e: RejectedExecutionException) {}; images.putIfAbsent(url, MISSING_PENDING) }
        return v as? ImageInfo
    }
    private object MISSING_PENDING
    private val NO_GUESS = DoubleArray(0)


    // PaintHost.image returns a drawable handle
    private val paintHost = object : PaintHost {
        override fun image(url: String): Any? = (images[url] as? ImageInfo)?.handle?.takeIf { it !is Element } ?: run { this@Page.image(url); null }
        override fun svgImage(url: String): Element? = svgDocs[url] as? Element
        override fun canvas(e: Element): Any? = canvasProvider?.invoke(e)
        override fun paintFrame(e: Element, g: Gfx, w: Double, h: Double, opts: PaintOptions) { frames.paint(e, g, w, h, opts) }
        override fun media(e: Element, create: Boolean): app.palladium.engine.media.MediaElementState? = if (create) media()?.stateFor(e) else mediaIfAny()?.stateFor(e, false)
    }
    var canvasProvider: ((Element) -> Any?)? = null

    // ------------------------------------------------------------------ viewport
    fun computeViewport() = synchronized(monitor) { computeViewport(viewport) }

    private fun computeViewport(viewport: Viewport) {
        // a frame is laid out at the size of its box: no viewport meta, no zoom
        if (parentPage != null) { layoutWidth = viewport.width.coerceAtLeast(1.0); layoutHeight = viewport.height.coerceAtLeast(1.0); initialScale = 1.0; return }
        val meta = doc.head?.childElements?.lastOrNull { it.isHtml("meta") && it.getAttribute("name")?.lowercase() == "viewport" }?.getAttribute("content")?.lowercase()
        var w: Double? = null; var scale: Double? = null
        if (meta != null) {
            for (part in meta.split(',', ';')) {
                val k = part.substringBefore('=').trim(); val v = part.substringAfter('=', "").trim()
                when (k) { "width" -> w = if (v == "device-width") viewport.width else v.toDoubleFast(); "initial-scale" -> scale = v.toDoubleFast() }
            }
            if (w == null && scale != null) w = viewport.width / scale!!
        }
        layoutWidth = (w ?: 980.0).coerceIn(200.0, 4000.0)
        initialScale = viewport.width / layoutWidth
        layoutHeight = viewport.height / initialScale
    }

    /** The environment the page is styled with; the one source for `@media` rules and scripts (`matchMedia`, `innerWidth`...). */
    fun env(): Env = synchronized(monitor) { env(viewport) }

    private fun env(viewport: Viewport): Env {
        computeViewport(viewport)
        return Env(layoutWidth, layoutHeight, darkMode, devicePixelRatio, 16.0, viewport.width, viewport.height, javascriptEnabled)
    }

    // ------------------------------------------------------------------ layout & paint
    private val styleTexts = ConcurrentHashMap<String, Stylesheet>()
    /** `<style>` text parsed once per page: the page's and its scripts' layouts then hold the same sheet objects and share [styleCache]. */
    internal fun parsedStyle(text: String): Stylesheet { if (styleTexts.size > 300) styleTexts.clear(); return styleTexts.getOrPut(text) { timing.allocating(timing.cssBytes) { CssParser.parse(text) } } }
    /** The last style pass, shared by the page's layouts and its scripts' (both under this page's monitor). */
    internal val styleCache = StyleCache()
    /** Every layout of this page (its own and its scripts'), for the diagnostics. */
    val layoutStats = LayoutStats()

    /** False for private tabs: no profile of their layouts. */
    @Volatile var profiling = true
    /** The profile of this page's load while it lasts (its layouts are part of it). */
    @Volatile var loadProfile: Profiler.Session? = null
    /** A layout outside a load (forced by a script, or the host's) profiled on its own: reported when slower than [PROFILE_LAYOUT_MS]. */
    internal fun <T> profiledLayout(what: String, f: () -> T): T {
        val s = if (profiling && loadProfile == null && layoutReports < 1) Profiler.begin(what) else null
        try { return f() } finally {
            if (s != null) Profiler.end(s, PROFILE_LAYOUT_MS, listOf("style and layout so far: " + layoutStats.summary())).let { if (it.isNotEmpty()) { layoutReports++; it.forEach(platform::log) } }
        }
    }
    @Volatile private var layoutReports = 0

    fun layout(): RenderTree = synchronized(monitor) {
        val viewportAtStart = viewport
        try { profiledLayout("layout") { layoutNow(viewportAtStart) }.also { Memory.check(this) } }
        catch (e: OutOfMemoryError) {
            // keep showing the last tree: the page is not laid out again until something changes it
            Memory.outOfMemory(this, "layout")
            tree?.also { clearDirty(viewportAtStart) } ?: throw e
        }
    }

    /** Everything this page and the engine can rebuild: parsed style texts, the style cache, the text-measure cache, the HTTP cache in memory, shared compiled scripts. */
    fun dropCaches() {
        styleTexts.clear(); styleCache.clear(); platform.measurer.trim(); http.cache.dropMemory(); Memory.dropShared()
        frames.forEachPage { it.styleTexts.clear(); it.styleCache.clear() }
    }
    /** The document's `adoptedStyleSheets` (script-made sheets), parsed, after all its own sheets, as the cascade orders them. */
    internal fun adoptedDocSheets(): List<Pair<Stylesheet, String>> =
        if (doc.adopted.isEmpty()) emptyList() else doc.adopted.mapNotNull { (it as? SheetSource)?.takeIf { s -> !s.disabled }?.let { s -> parsedStyle(s.text) to s.media } }

    /**
     * The stylesheets of the document's shadow trees, for the style engine to apply inside each tree only: for every shadow root reachable from the
     * document, its `<style>` elements and the stylesheet `<link>`s it holds (a link not fetched yet is asked for, and the page laid out when it arrives),
     * then its adopted sheets. Empty, and free, for a page that never made a shadow root.
     */
    internal fun scopedSheets(): List<ScopedSheet> {
        if (doc.shadowCount == 0) return emptyList()
        val root = doc.documentElement ?: return emptyList()
        val out = ArrayList<ScopedSheet>()
        for (h in sequenceOf(root) + root.deepDescendants()) {
            val sr = h.shadow ?: continue
            fun go(n: app.palladium.engine.dom.Node) {
                for (e in n.children) if (e is Element) {
                    if (e.isHtml("style")) out.add(ScopedSheet(sr, parsedStyle(e.textContent), e.getAttribute("media") ?: ""))
                    else if (e.isHtml("link")) {
                        val rel = (e.getAttribute("rel") ?: "").lowercase().let { Scan.splitWs(it) }
                        if ("stylesheet" in rel && "alternate" !in rel && !e.hasAttribute("disabled")) e.getAttribute("href")?.let { href ->
                            val abs = UrlUtil.resolve(doc.url, href.trim())
                            val have = cssCache[abs]
                            if (have != null) out.add(ScopedSheet(sr, have, e.getAttribute("media") ?: ""))
                            else try { cssFetches.computeIfAbsent(abs) { pool.submit<Stylesheet> { fetchCssOrEmpty(abs).also { cssCache[abs] = it; dirty = true; onInvalidate?.invoke() } } } } catch (x: RejectedExecutionException) {}
                        }
                    }
                    go(e)
                }
            }
            go(sr)
            for (a in sr.adopted) (a as? SheetSource)?.takeIf { !it.disabled }?.let { out.add(ScopedSheet(sr, parsedStyle(it.text), it.media)) }
        }
        return out
    }
    /** The load's stylesheets are collected: from here on, [refreshSheets] follows what scripts add. */
    @Volatile private var sheetsReady = false
    private var sheetsSeenVersion = -1

    /**
     * Stylesheets that scripts add after the load (`<style>` text, as the script loader of mobile Wikipedia's search does, and `<link>`s):
     * the layout sees them as the scripts' own forced layouts do. A linked sheet not fetched yet is asked for and the page laid out again
     * when it arrives. Under the monitor, before a layout.
     */
    private fun refreshSheets() {
        if (!sheetsReady || inLoad || sheetsSeenVersion == doc.version) return
        sheetsSeenVersion = doc.version
        val out = ArrayList<Pair<Stylesheet, String>>()
        if (javascriptEnabled) out.add(parsedStyle(PageLayout.NOSCRIPT) to "")
        val root = doc.documentElement ?: return
        for (e in sequenceOf(root) + root.descendants()) {
            if (e.isHtml("style")) out.add(parsedStyle(e.textContent) to (e.getAttribute("media") ?: ""))
            else if (e.isHtml("link")) {
                val rel = (e.getAttribute("rel") ?: "").lowercase().let { Scan.splitWs(it) }
                if ("stylesheet" !in rel || "alternate" in rel || e.hasAttribute("disabled")) continue
                val abs = UrlUtil.resolve(doc.url, (e.getAttribute("href") ?: continue).trim())
                val have = cssCache[abs]
                if (have != null) { out.add(have to (e.getAttribute("media") ?: "")); continue }
                try { cssFetches.computeIfAbsent(abs) { pool.submit<Stylesheet> { fetchCssOrEmpty(abs).also { cssCache[abs] = it; sheetsSeenVersion = -1; dirty = true; onInvalidate?.invoke() } } } } catch (e: RejectedExecutionException) {}
            }
        }
        out.addAll(adoptedDocSheets())
        if (out.size == sheets.size && out.indices.all { out[it].first === sheets[it].first && out[it].second == sheets[it].second }) return
        sheets.clear(); sheets.addAll(out); sheetsVersion++
    }

    private fun layoutNow(viewportAtStart: Viewport): RenderTree {
        refreshSheets()
        val v = doc.renderVersion
        val env = env(viewportAtStart)
        val sv = sheetsVersion
        val mv = mediaLayoutVersion
        layoutMisses.clear(); layoutThread = Thread.currentThread()
        val fv = fontSet.loadVersion.get()
        val scoped = scopedSheets()
        val t = try { Pipeline.layout(doc, env.vw, env.vh, measurer, this, env, sheets, useEmbedded = false, styleCache, layoutStats, scoped) } finally { layoutThread = null }
        tree = t; treeSheetsVersion = sv; treeFontsVersion = fv; treeMediaVersion = mv
        layoutDocVersion = v
        clearDirty(viewportAtStart)
        frames.layoutChildren(t)
        return t
    }

    /** Fetch images referenced from computed styles (backgrounds, masks, list markers) - blocking with timeout. */
    fun prefetchCssImages(timeoutMs: Long = 10000) {
        val t = tree ?: return
        val urls = LinkedHashSet<String>()
        for ((_, cs) in t.styles) {
            for (l in cs.backgrounds + cs.masks) (l.image as? BgImage.Url)?.let { urls.add(UrlUtil.resolve(doc.url, it.url)) }
            cs.listStyleImage?.let { if (it.startsWith("url(")) urls.add(UrlUtil.resolve(doc.url, StyleBuilder.unurl(it))) }
        }
        val futures = urls.filter { images[it] !is ImageInfo && images[it] !== MISSING }.take(200).map { u -> pool.submit { images.remove(u, MISSING_PENDING); loadImage(u) } }
        val deadline = System.currentTimeMillis() + timeoutMs
        for (f in futures) try { f.get(maxOf(1, deadline - System.currentTimeMillis()), TimeUnit.MILLISECONDS) } catch (e: Exception) {}
    }

    /**
     * The tree, laid out again if something may have changed it. A page marked dirty by its host (a viewport callback after the app came
     * back to the screen, with the same size) whose last tree is still what a layout would give keeps it: no second full layout.
     */
    fun ensureLayout(): RenderTree {
        if (tree != null && dirty) synchronized(monitor) {
            val viewportAtStart = viewport
            if (treeStillCurrentNow(viewportAtStart)) clearDirty(viewportAtStart)
        }
        if (dirty) return layout()
        val t = tree ?: return layout()
        if (frames.needsLayout()) synchronized(monitor) { frames.layoutChildren(t) }   // only a frame changed: it is laid out again, this page is not
        return t
    }

    /** Finishing a layout must not discard a resize that arrived while it was running. */
    private fun clearDirty(viewportAtStart: Viewport) = synchronized(viewportLock) {
        dirty = viewport !== viewportAtStart
    }
    /** A frame of this page (or one nested in it) changed: the host redraws and its next layout pass lays the frame out again. */
    internal fun frameInvalidated() { dirty = true; onInvalidate?.invoke() }

    /** Images the last [layout] asked for that weren't loaded, with the size it gave them (empty: none, such as a list marker's). */
    private val layoutMisses = ConcurrentHashMap<String, DoubleArray>()
    @Volatile private var layoutThread: Thread? = null
    @Volatile private var sheetsVersion = 0
    @Volatile private var treeSheetsVersion = -1
    @Volatile private var treeFontsVersion = -1
    /** Counts the times a media element learned its picture size (a layout made before it is out of date: see [treeStillCurrent]). */
    @Volatile internal var mediaLayoutVersion = 0
    @Volatile private var treeMediaVersion = 0
    override fun imageSizeGuessed(url: String, w: Double, h: Double) { if (Thread.currentThread() === layoutThread) layoutMisses[url] = doubleArrayOf(w, h) }

    /**
     * True if a layout now would give the same tree as the last one: same DOM, stylesheets and environment, and every image it
     * lacked either still missing or arrived with the size (or, given both attributes, the proportions) it was given. A page shown
     * early then needs no second full layout at the end of its load.
     */
    fun treeStillCurrent(): Boolean = synchronized(monitor) { treeStillCurrentNow() }
    private fun treeStillCurrentNow(viewport: Viewport = this.viewport): Boolean {
        val t = tree ?: return false
        if (t.doc !== doc || layoutDocVersion != doc.renderVersion || treeSheetsVersion != sheetsVersion || treeFontsVersion != fontSet.loadVersion.get() || treeMediaVersion != mediaLayoutVersion) return false
        val a = t.engine.env; val b = env(viewport)
        if (a.vw != b.vw || a.vh != b.vh || a.darkMode != b.darkMode || a.resolution != b.resolution || a.deviceW != b.deviceW || a.deviceH != b.deviceH || a.scripting != b.scripting) return false
        for ((u, g) in layoutMisses) {
            val i = images[u] as? ImageInfo ?: continue
            if (g.isEmpty()) return false
            val exact = g[0] == i.width && g[1] == i.height
            val sameRatio = g[0] > 0 && g[1] > 0 && i.height > 0 && kotlin.math.abs(g[0] / g[1] - i.width / i.height) < 0.01 * (g[0] / g[1])
            if (!exact && !sameRatio) return false
        }
        return true
    }

    fun painter(opts: PaintOptions): Painter = Painter(ensureLayout(), measurer, paintHost, opts)

    fun paint(g: Gfx, opts: PaintOptions) { painter(opts).paint(fontGfx(g)) }
    private fun fontGfx(g: Gfx): Gfx = if (fontSet.active) FontRunGfx(g, fontSet, measurer) else g

    /** Paint a specific (possibly stale) tree without triggering layout - for UI threads. */
    fun paintTree(t: RenderTree, g: Gfx, opts: PaintOptions) { Painter(t, measurer, paintHost, opts).paint(fontGfx(g)) }
    /** The node under (x, y) in [t]; a point inside an iframe gives a node of the frame's document ([intoFrames]; false stops at the `<iframe>` element). */
    fun hitTestTree(t: RenderTree, x: Double, y: Double, opts: PaintOptions, full: Boolean = false, intoFrames: Boolean = true): Node? =
        HitTest.at(t, { Painter(t, measurer, paintHost, opts).also { it.cullMargin = 0.0 } }, x, y, full, intoFrames) { lastControlHit = it }
    /** The media control the last hit test found under the point: the click that follows acts on it once. */
    @Volatile var lastControlHit: app.palladium.engine.media.MediaHit? = null

    fun hitTest(x: Double, y: Double, opts: PaintOptions): Node? {
        val t = ensureLayout()
        return HitTest.at(t, { Painter(t, measurer, paintHost, opts) }, x, y)
    }

    /**
     * Where [e]'s border box is in this page's document coordinates (x, y, width, height), for [e] of this page's document or of a frame
     * nested in it (then: the frame's content box plus the position inside the frame, less the frame's scroll). Null if it has no box.
     */
    fun absoluteRect(e: Element): DoubleArray? {
        val owner = e.document?.owner as? Page ?: return null
        if (owner === this) { val t = tree ?: return null; val b = t.boxes[e] ?: return null; val (x, y) = t.layout.docPos(b); return doubleArrayOf(x, y, b.w, b.h) }
        val fc = owner.frameContext ?: return null
        val outer = fc.host.absoluteRect(fc.element) ?: return null
        val inner = owner.absoluteRect(e) ?: return null
        val box = fc.host.tree?.boxes?.get(fc.element) as? ReplacedBox
        val ox = outer[0] + (box?.let { it.bl + it.pl } ?: 0.0); val oy = outer[1] + (box?.let { it.bt + it.pt } ?: 0.0)
        return doubleArrayOf(ox + inner[0] - owner.scrollX, oy + inner[1] - owner.scrollY, inner[2], inner[3])
    }
    /** The page that owns [n]'s document: this page or a frame nested in it (null for a node of no page). */
    fun ownerOf(n: Node?): Page? = (n?.document?.owner as? Page)?.takeIf { it.topPage === topPage }

    val contentHeight: Double get() = tree?.root?.let { maxOf(it.scrollH, it.h) } ?: 0.0
    val contentWidth: Double get() = tree?.root?.let { maxOf(it.scrollW, it.w) } ?: 0.0

    /**
     * The tab starts another page and this one is on its way out (it is still shown until the new one is). Everything that costs memory
     * and is not needed to keep showing it goes now, before the new page starts fetching and parsing: the scripts stop (the task running
     * now is interrupted, not waited for) and the runner lets go of its realm, downloads are cut, and the DOM's links into the script heap
     * are cut ([Document.detachScripts], on its own thread: it waits for the page's monitor, which a task that is still unwinding holds,
     * and nothing else waits for it). What is left is the document, its render tree and its decoded images: a still picture.
     */
    fun retire() {
        if (retired) return   // release() after retire(): everything below is done (and one collection per page left is enough)
        retired = true
        releaseMedia("navigating away")
        val sr = scripts; scripts = null
        sr?.release("navigating away")
        http.blobs.dropOwner(this)
        frames.retireAll()
        var ending = sr   // the release thread lets go of the runner (its timers, module table and queues) before it collects
        onImageSettled = null; onSheetSettled = null; onRealmCreated = null
        pool.shutdownNow(); fontSet.release(); synchronized(monitor) { fontTimerPool?.shutdownNow() }; for (t in poolThreads) http.abort(t); flushCancelled()
        styleTexts.clear(); styleCache.clear()
        val d = doc
        Memory.guard(Thread({ try { synchronized(monitor) { d.detachScripts() } } catch (e: Throwable) {}; detached.countDown(); ending?.awaitEnd(2000); ending = null; if (frameContext == null) Memory.collectAfterRetire() }, "palladium-release")).also { it.isDaemon = true }.start()
    }
    @Volatile private var retired = false
    /** Counts down once [retire]'s detaching walk is over (tests and measurements wait for it). */
    val detached = java.util.concurrent.CountDownLatch(1)

    /** The page is replaced for good: [retire], and its decoded images and render tree go as well (nothing shows it any more). */
    fun release() { retire(); frames.releaseAll(); images.clear(); tree = null }

    /** Stops the page's scripts and downloads; a download waiting on a slow server is cut ([HttpClient.abort]) so that its thread doesn't keep the page alive until the read times out. */
    fun shutdown() { releaseMedia("page closed"); scripts?.shutdown(); http.blobs.dropOwner(this); frames.shutdownAll(); pool.shutdownNow(); fontSet.release(); synchronized(monitor) { fontTimerPool?.shutdownNow() }; for (t in poolThreads) http.abort(t); flushCancelled() }

    // ---- fetches cut short by closing or leaving the page: not errors, one summary line instead of one per download
    private val fetching = java.util.concurrent.atomic.AtomicInteger()
    private val cancelledBy = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
    /** True if [e] is what a download throws when its thread was interrupted or its page shut down (the platform's flavours of "interrupted"). */
    fun isCancel(e: Throwable): Boolean = Thread.currentThread().isInterrupted || pool.isShutdown || generateSequence(e) { it.cause }.any { it is InterruptedException || it is java.io.InterruptedIOException || it is java.nio.channels.ClosedByInterruptException || it is CancellationException }
    fun noteCancelled(kind: String) { cancelledBy.computeIfAbsent(kind) { java.util.concurrent.atomic.AtomicInteger() }.incrementAndGet() }
    /** Run a download on a pool thread, and once the page is shut down and the last one has ended, say how many were cancelled. */
    internal fun <T> fetchingNow(f: () -> T): T { fetching.incrementAndGet(); try { return f() } finally { if (fetching.decrementAndGet() == 0) flushCancelled() } }
    internal fun flushCancelled() {
        if (!pool.isShutdown || fetching.get() != 0) return
        for (k in cancelledBy.keys) { val n = cancelledBy.remove(k)?.get() ?: 0; if (n > 0) platform.log("$k: $n cancelled (page closed)") }
    }

    companion object {
        /** Harness only: false makes new pages keep the fallback fonts (`PROFILE_FONTS=0`), to compare with and without web fonts. */
        @JvmField @Volatile var webFontsDefault = true
        /** Decoded pixels one page may hold (estimated from the images' sizes). */
        const val MAX_IMAGE_BYTES = 160L shl 20
        /** A size that differs by float noise (a view measured twice) is not a change: scripts would get a `resize` and the page a second layout. */
        private fun changedPx(a: Double, b: Double) = Math.abs(a - b) > 0.01
        /** What a new page's [scriptBudgetMs] starts as (the desktop harness raises it to see whether a stopped script would have finished). */
        @JvmField @Volatile var defaultScriptBudgetMs = 5000L
        /** `-Dpalladium.msg.trace`: every window.postMessage is logged with its sender, target and whether the target origin matched (desktop diagnostics). */
        @JvmField val MSG_TRACE = System.getProperty("palladium.msg.trace") != null
        /** Harness only: page scripts run this many times slower (a phone's pace), so the budgets see what they would there. */
        @JvmField @Volatile var scriptThrottle = 1.0
        /**
         * Slow-device factor (the Android emulator without hardware acceleration runs 10-20x slower than a phone): multiplies the script budgets, the
         * initial-scripts timeout, the long-task caps and the load waits of every page made afterwards. 1.0 (the phone) changes nothing. Set only by
         * the self-test's `timescale` extra (see NOTES-emulator.md).
         */
        @JvmField @Volatile var timeScale = 1.0
        fun scaledMs(ms: Long): Long = if (timeScale == 1.0) ms else (ms * timeScale).toLong()
        /** False: a callback that outruns its budget ends at once, as before the budget could be extended (`PROFILE_NOEXTEND=1`, for comparing). */
        @JvmField @Volatile var extendLongTasks = true
        /** The longest a callback that outran its budget may go on while its page is visible (see ScriptRunner.extender). */
        @JvmField @Volatile var longTaskCapMs = 20_000L
        /** The same for a frame of another origin: a human-verification widget computes for seconds on a phone, a runaway ad must still end. */
        @JvmField @Volatile var thirdPartyTaskCapMs = 8_000L
        private val BASE_TAG = Regex("<base\\s", RegexOption.IGNORE_CASE)
        private val DISABLED_ATTR = Regex("\\sdisabled[\\s=>/]", RegexOption.IGNORE_CASE)
        private val CSS_URL = Regex("url\\(\\s*(['\"]?)([^'\")]*)\\1\\s*\\)")
        private val LINK_TAG = Regex("<link\\s[^>]*>", RegexOption.IGNORE_CASE)
        private val ATTR_REL = Regex("\\srel\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))", RegexOption.IGNORE_CASE)
        private val ATTR_HREF = Regex("\\shref\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s>]+))", RegexOption.IGNORE_CASE)
        private val nextId = java.util.concurrent.atomic.AtomicInteger()
        /** Longest a page waits for its linked stylesheets (each request also has the HTTP client's own timeouts). */
        const val CSS_WAIT_MS = 20_000L
        /** Longest the first showing of a page waits for its render-blocking scripts once its styles are in. */
        const val RENDER_BLOCKING_WAIT_MS = 1000L
        /** Longest the load of a live page waits for its iframes (they go on loading and appear as they arrive). */
        const val FRAME_WAIT_MS = 3000L
        /** How long after a tap a frame may still take the page somewhere else (as browsers' transient user activation). */
        const val ACTIVATION_MS = 5000L
        /** Layouts outside a load at least this slow get a profile in the log (at most 3 per page). */
        const val PROFILE_LAYOUT_MS = 1000L
        /**
         * Parallel downloads per page (stylesheets, scripts, images). Over HTTP/1.1 every request needs a connection of its own;
         * 10 rather than a browser's 6 per host roughly halves the wait for a page with dozens of stylesheets (bing.com: 70).
         */
        val FETCH_THREADS = System.getenv("PALLADIUM_FETCH_THREADS")?.toIntOrNull() ?: 10
    }
}
