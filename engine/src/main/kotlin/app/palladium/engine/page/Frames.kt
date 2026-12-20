package app.palladium.engine.page

import app.palladium.engine.dom.Element
import app.palladium.engine.js.JSObject
import app.palladium.engine.js.Realm
import app.palladium.engine.js.dom.WindowProxy
import app.palladium.engine.js.dom.WindowTarget
import app.palladium.engine.layout.RenderTree
import app.palladium.engine.layout.ReplacedBox
import app.palladium.engine.layout.UrlUtil
import app.palladium.engine.net.Request
import app.palladium.engine.net.Response
import app.palladium.engine.net.RequestPolicy
import app.palladium.engine.paint.Gfx
import app.palladium.engine.paint.HitGfx
import app.palladium.engine.paint.PaintOptions
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger

/** Limits that protect a small heap from pages made of frames (NOTES-iframes.md). */
object FrameLimits {
    /** Frames inside frames: a frame at this depth makes no frames of its own (they stay blank). */
    const val MAX_DEPTH = 5
    /** Frames in a whole page (every level): the ones after these stay blank. */
    const val MAX_FRAMES = 30
    /** A frame's own download pool (the page's has 10 threads; it is shared by what the frame fetches). */
    const val FETCH_THREADS = 3
}

/** The log of a frame's page says which frame it is. */
private class FramePlatform(private val base: app.palladium.engine.page.Platform, private val tag: String) : app.palladium.engine.page.Platform by base {
    override fun log(msg: String) = base.log("[$tag] $msg")
}

/**
 * The `<iframe>` elements of one page's document and the browsing contexts they hold ([FrameContext]). Created by [Page]; everything that
 * needs the frames of a page (loading, layout, painting, hit tests, tear-down) goes through here.
 */
class FrameSet(private val page: Page) {
    private val list = CopyOnWriteArrayList<FrameContext>()
    private val waitLock = Object()
    val size: Int get() = list.size
    operator fun get(i: Int): FrameContext? = list.getOrNull(i)
    fun forElement(e: Element): FrameContext? = list.firstOrNull { it.element === e }
    fun findNamed(name: String): FrameContext? {
        for (c in list) { if (c.element.getAttribute("name") == name || c.page?.frameName == name) return c; c.page?.frames?.findNamed(name)?.let { return it } }
        return null
    }
    inline fun forEachPage(f: (Page) -> Unit) { for (c in allContexts()) c.page?.let(f) }
    inline fun anyPage(f: (Page) -> Boolean): Boolean { for (c in allContexts()) { val p = c.page; if (p != null && f(p)) return true }; return false }
    /** Every context of this page's frame tree, nested ones included. */
    fun allContexts(): List<FrameContext> { if (list.isEmpty()) return emptyList(); val out = ArrayList<FrameContext>(); for (c in list) { out.add(c); c.page?.frames?.let { out.addAll(it.allContexts()) } }; return out }

    /** Make contexts for the document's iframes that have none (parse time; the page's scripts add theirs through [elementsInserted]). */
    fun start() {
        val root = page.doc.documentElement ?: return
        for (e in sequenceOf(root) + root.deepDescendants()) if (e.isHtml("iframe") && e.isConnected) open(e)
    }
    private fun open(e: Element) {
        if (forElement(e) != null) return
        val top = page.topPage
        if (Page.MSG_TRACE) page.platform.log("frames: open <iframe name=${e.getAttribute("name")} src=${e.getAttribute("src")?.take(70)}> connected=${e.isConnected}")
        val c = FrameContext(page, e)
        if (page.frameDepth >= FrameLimits.MAX_DEPTH || top.frameCount.get() >= FrameLimits.MAX_FRAMES) {
            c.blocked = true
            page.platform.log("frames: not loading an iframe (${if (page.frameDepth >= FrameLimits.MAX_DEPTH) "nested over ${FrameLimits.MAX_DEPTH} deep" else "more than ${FrameLimits.MAX_FRAMES} frames on this page"})")
        } else top.frameCount.incrementAndGet()
        list.add(c)
        page.scriptRunner()?.syncFrameIndices()
        c.loadFromAttributes()
    }
    /** Script thread: nodes were inserted into the document. */
    fun elementsInserted(nodes: List<app.palladium.engine.dom.Node>) {
        for (n in nodes) if (n is Element) for (e in sequenceOf(n) + n.deepDescendants()) if (e.isHtml("iframe") && e.isConnected) open(e)
    }
    /** Script thread: an attribute of [e] changed (`src` and `srcdoc` navigate the frame). */
    fun attributeChanged(e: Element, name: String) {
        if (!e.isHtml("iframe") || (name != "src" && name != "srcdoc")) return
        if (Page.MSG_TRACE) page.platform.log("frames: $name of <iframe name=${e.getAttribute("name")}> set to ${e.getAttribute(name)?.take(70)} connected=${e.isConnected} known=${forElement(e) != null}")
        val c = forElement(e) ?: run { if (e.isConnected) open(e); return }
        if (name == "src" && e.hasAttribute("srcdoc")) return   // srcdoc wins
        c.loadFromAttributes()
    }

    /** Frames whose iframe element left the document are closed. */
    private fun sweep() {
        var removed = false
        for (c in list) if (!c.element.isConnected && !c.closed) { c.close(); list.remove(c); page.topPage.frameCount.decrementAndGet(); removed = true }
        if (removed) page.scriptRunner()?.syncFrameIndices()
    }

    /** True if some frame's document has changed and needs laying out (or has no layout yet). */
    fun needsLayout(): Boolean {
        for (c in list) { val p = c.page ?: continue; if (p.dirty || p.tree == null || p.frames.needsLayout()) return true }
        return false
    }
    /** After [tree] (this page's layout): every frame gets its box's size and is laid out when it changed. Holds the frame tree's monitor. */
    fun layoutChildren(tree: RenderTree) {
        if (list.isEmpty()) return
        sweep()
        for (c in list) c.layoutIn(tree)
    }
    fun paint(e: Element, g: Gfx, w: Double, h: Double, opts: PaintOptions) {
        val c = forElement(e) ?: return
        val child = c.page ?: return
        val t = child.tree ?: return
        val o = PaintOptions(child.scrollX, child.scrollY, w, h, opts.focus, opts.caretOn, emptyList(), opts.darkMode, opts.hideFocusedControl, transparent = true)
        if (g is HitGfx) {
            if (!g.intoFrames || g.clippedNow) return
            val (lx, ly) = g.localPoint() ?: return
            if (lx < 0 || ly < 0 || lx >= w || ly >= h) return
            child.hitTestTree(t, lx, ly, o)?.let { g.hit = it }
        } else child.paintTree(t, g, o)
    }

    /** Waits until every frame of this page (nested ones included) has finished loading, at most [ms] (they go on after that). */
    fun awaitLoaded(ms: Long) {
        val end = System.nanoTime() + ms * 1_000_000
        synchronized(waitLock) {
            while (anyLoading()) {
                val left = (end - System.nanoTime()) / 1_000_000
                if (left <= 0) return
                try { waitLock.wait(minOf(left, 50)) } catch (e: InterruptedException) { Thread.currentThread().interrupt(); return }
            }
        }
    }
    fun anyLoading(): Boolean { for (c in list) if (c.loading || c.page?.frames?.anyLoading() == true) return true; return false }
    internal fun loadingChanged() { synchronized(waitLock) { waitLock.notifyAll() }; page.parentPage?.frames?.loadingChanged() }

    // ---- tear-down (the page is leaving, or being stopped)
    fun retireAll() { for (c in list) c.close(retire = true) }
    fun releaseAll() { for (c in list) c.close(retire = false); list.clear() }
    fun shutdownAll() { for (c in list) { c.markClosed(); c.page?.shutdown() } }

    companion object {
        /** `scheme://host[:port]` of [url] without a default port, or "null" (no host, not http(s)). */
        fun originOfUrl(url: String): String = try {
            java.net.URI(url).let { u -> if (u.host != null && (u.scheme == "http" || u.scheme == "https")) normalizeOrigin("${u.scheme}://${u.rawAuthority}") else "null" }
        } catch (e: Exception) { "null" }
        fun normalizeOrigin(o: String): String {
            val s = o.trim().lowercase().trimEnd('/')
            return when { s.startsWith("http://") && s.endsWith(":80") -> s.removeSuffix(":80"); s.startsWith("https://") && s.endsWith(":443") -> s.removeSuffix(":443"); else -> s }
        }
    }
}

/** Common part of the window objects of a top-level page and of a frame: what other windows may do with them. */
abstract class WindowContext : WindowTarget {
    /** The document shown now (for a frame: the initial blank document is made on demand). */
    abstract fun current(): Page?
    protected abstract val inheritedOrigin: String
    @Volatile private var proxy: WindowProxy? = null
    /** The one WindowProxy of this browsing context. */
    fun windowObject(): WindowProxy = proxy ?: synchronized(this) { proxy ?: WindowProxy(this).also { proxy = it } }

    override fun originText(): String = current()?.origin() ?: inheritedOrigin
    override fun globalOrNull(): JSObject? = current()?.scriptGlobal()
    override fun accessibleFrom(caller: Realm?): Boolean {
        val cp = caller?.hostPage as? Page ?: return false
        val me = current()
        if (me != null && cp === me) return true
        val o = originText()
        return o != "null" && o == cp.origin()
    }
    override fun childCount(): Int = current()?.frames?.size ?: 0
    override fun childWindow(i: Int): Any? = current()?.frames?.get(i)?.windowObject()
    override fun childWindowNamed(name: String): Any? { val fs = current()?.frames ?: return null; for (i in 0 until fs.size) { val c = fs[i]; if (c != null && !c.blocked && name.isNotEmpty() && c.element.getAttribute("name") == name) return c.windowObject() }; return null }
    override fun postMessageFrom(caller: Realm, data: Any?, targetOrigin: String, transfer: List<Any?>) { current()?.postMessage(caller, data, targetOrigin, transfer) }
}

/** The window of a top-level page, as another origin's frame sees it (`window.top` of a cross-origin frame). */
class TopContext(private val page: Page) : WindowContext() {
    override fun current(): Page? = page
    override val inheritedOrigin: String get() = "null"
    override val isClosed: Boolean get() = false
    override fun navigateFrom(caller: Realm?, url: String) {
        val cp = caller?.hostPage as? Page
        val abs = UrlUtil.resolve(cp?.doc?.url ?: page.doc.url, url.trim())
        if (abs.startsWith("javascript:", true)) return
        // a frame of another origin (an ad) takes the page away only for a tap it just got; sandboxes say their own
        if (cp != null && cp !== page && (!cp.mayNavigateTop(cp.recentlyActivated()) || (cp.thirdParty && !cp.recentlyActivated()))) { page.platform.log("frames: a frame tried to navigate the page without a tap, blocked: ${abs.take(100)}"); return }
        page.onNavigate?.invoke(abs, false)
    }
    override fun parentFor(viewer: Realm?): Any? = page.windowFor(viewer)
    override fun topFor(viewer: Realm?): Any? = page.windowFor(viewer)
}

/**
 * One browsing context nested in a page: the `<iframe>` element in the host's document, the document it shows now ([page]; replaced at every
 * navigation) and its window object. Loads on the host's fetch pool through the host's HTTP client (cookies and cache are the same),
 * announces its page as soon as the document is parsed (so its scripts see `window.parent` and the parent can already post to it), runs its
 * scripts on the host's script thread, and fires `load` at the iframe element when it is done.
 */
class FrameContext(val host: Page, val element: Element) : WindowContext() {
    @Volatile var page: Page? = null
    @Volatile var loading = false; private set
    @Volatile var closed = false; private set
    /** Over the limits: stays blank, has no window. */
    @Volatile var blocked = false
    private val gen = AtomicInteger()
    /** Frame sizes are read from the host's layout; until it has one, the attributes (or 300x150). */
    private fun attrSize(a: String, def: Double) = element.getAttribute(a)?.trim()?.let { v -> app.palladium.engine.css.Scan.leadingNumber(v)?.toDoubleOrNull()?.takeIf { v.endsWith("%").not() && it > 0 } } ?: def

    // ---- sandbox
    val sandboxFlags: Set<String> get() = (element.getAttribute("sandbox") ?: "").lowercase().split(' ', '\t', '\n', '\r').filter { it.isNotEmpty() }.toSet()
    val isSandboxed: Boolean get() = element.hasAttribute("sandbox")
    val scriptsAllowed: Boolean get() = !isSandboxed || "allow-scripts" in sandboxFlags
    val opaqueOrigin: Boolean get() = isSandboxed && "allow-same-origin" !in sandboxFlags

    override val inheritedOrigin: String get() = if (opaqueOrigin) "null" else host.origin()
    override val isClosed: Boolean get() = closed
    /** The frame's current document, the initial blank one (made on demand, on the script thread) if it has none yet. */
    override fun current(): Page? = if (blocked) null else page ?: blankPage()

    @Synchronized private fun blankPage(): Page? {
        page?.let { return it }
        if (closed || !host.javascriptEnabled) return null
        val p = newChild("about:blank", inherit = true)
        p.loadHtml(BLANK, "about:blank")
        page = p
        host.frameInvalidated()
        return p
    }

    // ---- navigation
    /** The frame shows what `src`/`srcdoc` say now (an iframe with neither shows about:blank: no document is made until something asks for it). */
    fun loadFromAttributes() {
        if (blocked || closed) return
        val srcdoc = element.getAttribute("srcdoc")
        val src = element.getAttribute("src")?.trim().orEmpty()
        when {
            srcdoc != null -> loadHtmlDocument(srcdoc, host.doc.url, inherit = true)
            src.isEmpty() || src.equals("about:blank", true) -> if (page != null) loadHtmlDocument(BLANK, "about:blank", inherit = true) else host.scriptRunner()?.postElementEvent(element, "load")   // the initial blank document is "loaded" at once
            src.startsWith("javascript:", true) -> {}
            else -> {
                // Snapshot the iframe's policy for this src navigation before the asynchronous fetch.
                // A comma-separated list is valid in a response header, not an element attribute.
                val attr = element.getAttribute("referrerpolicy")?.takeUnless { ',' in it }
                val policy = RequestPolicy.parsePolicy(attr).ifEmpty { host.referrerPolicy }
                navigate(UrlUtil.resolve(host.doc.url, src), policy = policy)
            }
        }
    }

    private fun loadHtmlDocument(html: String, url: String, inherit: Boolean) {
        val g = gen.incrementAndGet()
        loading = true
        val ok = try { host.submitFetch { runLoad(g) { Response(url, 200, mapOf("content-type" to listOf("text/html")), html.toByteArray(Charsets.UTF_8)) to inherit } }; true } catch (e: RejectedExecutionException) { false }
        if (!ok) { loading = false; host.frames.loadingChanged() }
    }

    /** Load [url] into the frame (a link, a form, `location`, a `src` change); the document shown now stays until the new one is parsed. */
    fun navigate(url: String, method: String = "GET", body: ByteArray? = null, contentType: String? = null, policy: String = host.referrerPolicy) {
        if (blocked || closed) return
        if (url.startsWith("javascript:", true)) return
        val g = gen.incrementAndGet()
        loading = true
        val ok = try { host.submitFetch { runLoad(g, policy) { fetch(url, method, body, contentType, policy) } }; true } catch (e: RejectedExecutionException) { false }
        if (!ok) { loading = false; host.frames.loadingChanged() }
    }

    private fun fetch(url: String, method: String, body: ByteArray?, contentType: String?, policy: String): Pair<Response?, Boolean> {
        if (url.startsWith("data:", true)) return (dataResponse(url)?.let { it to false }) ?: (null to false)
        if (url.equals("about:blank", true)) return Response("about:blank", 200, mapOf("content-type" to listOf("text/html")), BLANK.toByteArray()) to true
        if (!(url.startsWith("http:", true) || url.startsWith("https:", true) || url.startsWith("file:", true))) return null to false
        val headers = HashMap<String, String>(); if (contentType != null) headers["Content-Type"] = contentType
        // a navigation of an iframe: Sec-Fetch-Dest: iframe, the embedder's URL as the initiator (what makes it cross-site for an ad), its policy for the Referer
        return host.http.fetch(Request(url, method, headers, body, host.url, mode = "navigate", destination = "iframe", referrerPolicy = policy, initiator = host.url)) to false
    }

    private fun dataResponse(url: String): Response? {
        val comma = url.indexOf(','); if (comma < 0) return null
        val meta = url.substring(5, comma); val payload = url.substring(comma + 1)
        val b64 = meta.endsWith(";base64", true)
        val mime = meta.substringBefore(';').ifEmpty { "text/plain" }
        val bytes = try { if (b64) java.util.Base64.getMimeDecoder().decode(payload) else java.net.URLDecoder.decode(payload.replace("+", "%2B"), "UTF-8").toByteArray(Charsets.UTF_8) } catch (e: Exception) { return null }
        return Response(url, 200, mapOf("content-type" to listOf(if (meta.contains("charset=", true)) meta else "$mime; charset=utf-8")), bytes)
    }

    /** Pool thread: fetch, parse and run one navigation. [get] gives the response and whether the document inherits the host's origin. */
    private fun runLoad(g: Int, policy: String = host.referrerPolicy, get: () -> Pair<Response?, Boolean>) {
        var child: Page? = null
        try {
            val (resp, inherit) = get()
            if (g != gen.get() || closed || resp == null) return
            val mt = resp.mimeType
            val renderable = resp.ok && (mt.isEmpty() || mt.contains("html") || mt.startsWith("text/") || mt.startsWith("image/") || mt.contains("xml") || mt == "application/json")
            if (!renderable || resp.header("content-disposition")?.lowercase()?.startsWith("attachment") == true) { host.platform.log("frames: ${resp.url.take(100)} is not shown in a frame (HTTP ${resp.status}, $mt)"); return }
            refusal(resp)?.let { host.platform.log("frames: ${resp.url.take(100)} refused to be framed ($it)"); return }
            val c = newChild(resp.url, inherit, policy)
            child = c; inFlight = c
            if (closed) { c.shutdown() }
            c.onParsed = { if (g == gen.get() && !closed) install(c) }
            c.loadResponse(resp)
            if (g != gen.get() || closed) { if (page !== c) c.release(); child = null; return }
            install(c)   // (a no-op when the parse hook did it)
            child = null
            if (host.timersStarted) c.startTimers()
            host.scriptRunner()?.postElementEvent(element, "load")
        } catch (e: Throwable) {
            if (!host.isCancel(e)) host.platform.log("frames: load failed: ${e.javaClass.simpleName}: ${e.message}")
            child?.let { if (page !== it) it.release() }
        } finally {
            inFlight = null
            if (g == gen.get()) { loading = false; host.frames.loadingChanged() }
        }
    }

    /** `X-Frame-Options` and the `frame-ancestors` of `Content-Security-Policy`: why this response may not be shown in this frame, or null. */
    private fun refusal(resp: Response): String? {
        val hostOrigin = host.topPage.origin()
        val respOrigin = FrameSet.originOfUrl(resp.url)
        resp.header("x-frame-options")?.lowercase()?.let { v ->
            val first = v.substringBefore(',').trim()
            if (first == "deny") return "X-Frame-Options: DENY"
            if (first == "sameorigin" && respOrigin != hostOrigin) return "X-Frame-Options: SAMEORIGIN"
        }
        val csp = resp.headers.entries.firstOrNull { it.key.equals("content-security-policy", true) }?.value?.joinToString(",") ?: return null
        for (policy in csp.split(',')) {
            val fa = policy.split(';').map { it.trim() }.firstOrNull { it.startsWith("frame-ancestors", true) } ?: continue
            val sources = fa.substringAfter(' ', "").trim().split(' ').filter { it.isNotEmpty() }.map { it.lowercase() }
            val allowed = sources.any { s -> s == "*" || (s == "'self'" && respOrigin == hostOrigin) || (s != "'none'" && !s.startsWith("'") && sourceMatches(s, hostOrigin)) }
            if (!allowed) return "frame-ancestors ${sources.joinToString(" ")}"
        }
        return null
    }
    private fun sourceMatches(src: String, origin: String): Boolean {
        val o = try { java.net.URI(origin) } catch (e: Exception) { return false }
        val host = o.host ?: return false
        val s = src.removePrefix("https://").removePrefix("http://").substringBefore('/')
        val sh = s.substringBefore(':')
        return if (sh.startsWith("*.")) host.endsWith(sh.substring(1)) else host == sh
    }

    /** The parsed [child] becomes the frame's document. */
    private fun install(child: Page) {
        val old: Page?
        synchronized(host.monitor) {
            old = page
            if (old === child) return
            page = child
        }
        old?.release()
        host.frameInvalidated()
    }

    private fun newChild(url: String, inherit: Boolean, policy: String = host.referrerPolicy): Page {
        val n = host.topPage.frameCount.get()
        val p = Page(FramePlatform(host.platform, "frame $n ${FrameSet.originOfUrl(url).removePrefix("https://")}".trimEnd()), host.http, FrameLimits.FETCH_THREADS)
        p.parentPage = host; p.frameContext = this; p.frameDepth = host.frameDepth + 1; p.monitor = host.monitor
        p.javascriptEnabled = host.javascriptEnabled && scriptsAllowed
        p.liveScripts = host.liveScripts
        p.sessionStorage = host.sessionStorage
        p.scriptBudgetMs = host.scriptBudgetMs; p.scriptTimeoutMs = host.scriptTimeoutMs; p.virtualTimerMs = host.virtualTimerMs
        p.maxInsertedScripts = host.maxInsertedScripts; p.maxInsertedScriptBytes = host.maxInsertedScriptBytes
        p.devicePixelRatio = host.devicePixelRatio; p.darkMode = host.darkMode
        val (w, h) = sizeNow(); p.deviceWidth = w; p.deviceHeight = h
        p.referrer = RequestPolicy.referer(host.url, url, policy) ?: ""
        p.profiling = false
        p.originOverride = when { opaqueOrigin -> "null"; inherit -> host.origin(); else -> null }
        p.thirdParty = (p.originOverride ?: FrameSet.originOfUrl(url)) != host.topPage.origin()
        if (p.thirdParty) p.scriptBudgetMs = maxOf(500L, host.scriptBudgetMs / 2)
        p.frameName = element.getAttribute("name") ?: ""
        p.scriptsVisible = host.scriptsVisible
        p.onInvalidate = { host.frameInvalidated() }
        p.onNavigate = { u, _ -> navigate(u) }
        p.onSubmit = { f, s -> submit(f, s) }
        p.onScrollRequest = { x, y -> scrollTo(x, y) }
        return p
    }

    private fun submit(form: Element, submitter: Element?) {
        val p = page ?: return
        val s = app.palladium.engine.browser.Forms.submission(form, submitter, p.doc.url) ?: return
        val ctx = p.navigationTarget(s.target)
        if (ctx != null) ctx.navigate(s.url, s.method, s.body, s.contentType)
        else if (s.target.equals("_top", true) || s.target.equals("_parent", true)) { if (p.mayNavigateTop(p.recentlyActivated())) host.topPage.onNavigate?.invoke(s.url, false) else host.platform.log("frames: a sandboxed frame may not navigate the page: ${s.url.take(100)}") }
    }

    // ---- size, layout, scrolling
    /** The content box of the iframe in pixels: from the host's layout, else from `width`/`height`. */
    fun sizeNow(): Pair<Double, Double> {
        (host.tree?.boxes?.get(element) as? ReplacedBox)?.let { return it.contentW to it.contentH }
        return attrSize("width", 300.0) to attrSize("height", 150.0)
    }
    internal fun layoutIn(tree: RenderTree) {
        val child = page ?: return
        val box = tree.boxes[element] as? ReplacedBox ?: return   // display: none: nothing to lay out
        val w = box.contentW; val h = box.contentH
        if (child.deviceWidth != w || child.deviceHeight != h) { child.deviceWidth = w; child.deviceHeight = h; child.dirty = true }
        child.ensureLayout()
    }
    private fun scrollTo(x: Double, y: Double) { val p = page ?: return; p.scrollX = x.coerceIn(0.0, maxOf(0.0, p.contentWidth - p.deviceWidth)); p.scrollY = y.coerceIn(0.0, maxOf(0.0, p.contentHeight - p.deviceHeight)); p.frameInvalidated() }
    /** A touch drag of (dx, dy) CSS px inside the frame: scrolls its document; true if it moved. */
    fun scrollBy(dx: Double, dy: Double): Boolean {
        val p = page ?: return false
        val nx = (p.scrollX + dx).coerceIn(0.0, maxOf(0.0, p.contentWidth - p.deviceWidth)); val ny = (p.scrollY + dy).coerceIn(0.0, maxOf(0.0, p.contentHeight - p.deviceHeight))
        if (nx == p.scrollX && ny == p.scrollY) return false
        p.scrollX = nx; p.scrollY = ny; host.frameInvalidated(); return true
    }

    // ---- lifetime
    /** The document being fetched, parsed and scripted on a pool thread right now (not yet [page]). */
    @Volatile private var inFlight: Page? = null
    /** Closing stops a document that is still loading at once (its scripts run inside the load, which may take long): not when its load ends. */
    internal fun markClosed() { closed = true; gen.incrementAndGet(); inFlight?.shutdown() }
    /** The iframe element left the document, or the host page goes: scripts, timers and downloads stop, memory is let go. [retire]: the picture stays (the host is still shown). */
    fun close(retire: Boolean = false) {
        markClosed()
        val p = page
        if (p != null) {
            if (retire) p.retire()
            else {
                // a window another window still holds keeps its realm for the built-ins (`win.eval`, `win.Function`): only if it had been made, and with nothing of the page running
                // only a blank frame's (scripts take such a window as a clean source of built-ins, then remove the iframe): a real document must not be kept alive by a window someone holds
                val r = if (p.url.equals("about:blank", true)) p.scriptRunner()?.realmIfMade() else null
                p.release(); page = null
                if (r != null) { r.interrupted = false; windowObject().detached = r.global }   // the proxy (so only a script that holds the window) keeps the realm
            }
        }   // a window object a script still holds must not keep the document alive
        if (loading) { loading = false; host.frames.loadingChanged() }
    }

    // ---- WindowTarget
    override fun navigateFrom(caller: Realm?, url: String) {
        val base = (caller?.hostPage as? Page)?.doc?.url ?: host.doc.url
        navigate(UrlUtil.resolve(base, url.trim()))
    }
    override fun parentFor(viewer: Realm?): Any? = host.windowFor(viewer)
    override fun topFor(viewer: Realm?): Any? = host.topPage.windowFor(viewer)

    private companion object { const val BLANK = "<!DOCTYPE html><html><head></head><body></body></html>" }
}
