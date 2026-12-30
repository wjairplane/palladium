package app.palladium.engine.browser

import app.palladium.engine.dom.*
import app.palladium.engine.layout.UrlUtil
import app.palladium.engine.net.*
import app.palladium.engine.page.*
import app.palladium.engine.paint.PaintOptions
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledThreadPoolExecutor

class HistoryEntry(var url: String, var title: String, var scrollY: Double = 0.0, val method: String = "GET", val body: ByteArray? = null, val contentType: String? = null) {
    /** [Page.id] of the document this entry belongs to (0 = not known): moving between entries of the open document doesn't reload. */
    var docId = 0
    /** history.pushState/replaceState state, as JSON. */
    var state: String? = null
    /** The page that led here and its Referrer-Policy: a reload or Back sends the same `Referer` again, as browsers do. */
    var referrer: String? = null
    var referrerPolicy = ""
}

/** Callbacks into the UI layer. Invoked on the loader thread unless stated; UI must post to its main thread. */
interface TabListener {
    fun onLoadStarted(tab: Tab, url: String) {}
    fun onLoadFinished(tab: Tab) {}
    fun onLoadFailed(tab: Tab, url: String, error: String) {}
    fun onInvalidate(tab: Tab) {}
    /** The picture changed but the layout did not (a video frame, media controls): draw again. Default: [onInvalidate]. */
    fun onRepaint(tab: Tab) = onInvalidate(tab)
    fun onOpenInNewTab(tab: Tab, url: String) {}
    fun onDownload(tab: Tab, url: String, mime: String, disposition: String?) {}
    fun onExternalUrl(tab: Tab, url: String) {}
    fun onFocusInput(tab: Tab, e: Element?) {}
    fun onSelectRequested(tab: Tab, e: Element) {}
    fun onScrollTo(tab: Tab, y: Double) {}
    /** A script scrolled the page to (x, y); hosts that can scroll horizontally override this. */
    fun onScrollTo(tab: Tab, x: Double, y: Double) = onScrollTo(tab, y)
    /** The tab's URL changed without a load (history.pushState/replaceState, a fragment, back/forward within the page). Default: [onInvalidate], which also refreshes the address bar. */
    fun onUrlChanged(tab: Tab) = onInvalidate(tab)
    /**
     * A page script asked the tab to do something (navigate, change its URL, go back). Called on the page's script thread, which
     * must never wait for the tab: run [action] on the thread that drives the tab (the app posts it to the UI thread). Default: now.
     */
    fun onScriptAction(tab: Tab, action: () -> Unit) = action()
    /** [Tab.progress] changed during a load (from the loader or the script thread). */
    fun onProgress(tab: Tab) {}
    /** The engine ran out of memory (see [Tab.outOfMemory]): the tab's pages had their scripts stopped. Show a message; the app is still running. Any thread. */
    fun onOutOfMemory(tab: Tab, where: String) {}
}

class Tab(val platform: Platform, val http: HttpClient, var listener: TabListener? = null) : Memory.Victim {
    /** The tab's `sessionStorage`: kept while the tab lives (across navigation and reloads), gone with it; never written to disk. */
    private val sessionStorage = WebStorage()
    @Volatile var page: Page = newPage()
    val history = ArrayList<HistoryEntry>()
    var index = -1
    @Volatile var loading = false
    @Volatile var progress = 0
        set(v) { if (field != v) { field = v; listener?.onProgress(this) } }
    var private = false
    var searchTemplate = "https://html.duckduckgo.com/html/?q=%s"
    var deviceWidth = 400.0; var deviceHeight = 800.0
    /** Screen pixels per CSS pixel of the device (media queries, `devicePixelRatio`, which `srcset` image is picked). */
    var devicePixelRatio = 2.0
    var darkMode = false
    var javascriptEnabled = false
    @Volatile private var generation = 0
    /** The page being loaded (its scripts already run and may navigate), until it replaces [page]. */
    @Volatile private var loadingPage: Page? = null
    private val viewportLock = Any()
    private val loader = Executors.newSingleThreadExecutor { r -> Memory.guard(Thread(r, "palladium-loader")).also { it.isDaemon = true; app.palladium.engine.page.Profiler.watch(it) } }
    private var current: Future<*>? = null
    init { Memory.register(this) }

    /**
     * Memory ran out somewhere in the engine (an engine thread died of an OutOfMemoryError: [Memory.threadFault]): the scripts of the
     * shown page and of the page being loaded stop and the caches are dropped, so the heap comes back; the page stays as it is and the
     * listener tells the user. Any thread.
     */
    override fun outOfMemory(where: String) {
        for (p in listOfNotNull(page, loadingPage).distinct()) try { Memory.outOfMemory(p, where) } catch (_: Throwable) {}
        listener?.onOutOfMemory(this, where)
    }

    override fun pagesInUse(): List<Page> = listOfNotNull(page, loadingPage).distinct()

    /** A measured viewport applies both to the displayed document and to one still loading behind it. */
    fun updateViewport(width: Double, height: Double) {
        synchronized(viewportLock) {
            deviceWidth = width
            deviceHeight = height
            val shown = page
            shown.updateViewport(width, height)
            loadingPage?.takeIf { it !== shown }?.updateViewport(width, height)
        }
    }

    private fun publishPage(p: Page, finished: Boolean) {
        val old = synchronized(viewportLock) {
            p.updateViewport(deviceWidth, deviceHeight)
            val previous = page
            page = p
            if (finished) loadingPage = null
            previous
        }
        p.setScriptsVisible(visible)
        if (old !== p) old.release()
    }

    val url: String get() = history.getOrNull(index)?.url ?: page.url
    val title: String get() = page.title.ifEmpty { url }
    val canGoBack get() = index > 0
    val canGoForward get() = index < history.size - 1

    /**
     * False while the tab is in the background or the app isn't on screen: its page's timers wait. Set from the UI thread without a
     * lock: both this and the loader's page swap write their field and then read the other's (both volatile), so whichever runs
     * second applies the current value to the new page.
     */
    @Volatile var visible = true
        set(v) { field = v; page.setScriptsVisible(v) }
    /** True while the page's scripts still have timers or animation frames pending. */
    val scriptsBusy: Boolean get() = page.scriptsBusy
    /** Stops the page's scripts (timers, animation frames, a runaway loop). The page stays as it is until reloaded. */
    fun stopScripts() = page.stopScripts()

    private fun newPage() = Page(platform, http).also { p ->
        p.sessionStorage = sessionStorage
        p.liveScripts = true
        p.onInvalidate = { listener?.onInvalidate(this) }
        p.onRepaint = { listener?.onRepaint(this) }
        p.onScrollRequest = { x, y -> listener?.onScrollTo(this, x, y) }   // window.scrollTo & co from page scripts
        p.onNavigate = { u, replace -> fromScript(p) { scriptLoad(p, u, replace) } }
        p.onUrlChange = { u, replace, state, fragment -> fromScript(p) { urlChanged(p, u, replace, state, fragment) } }
        p.onHistoryGo = { n -> fromScript(p) { go(n) } }
        p.onSubmit = { f, s -> fromScript(p) { performSubmit(f, s) } }
        p.onActivate = { n -> fromScript(p) { scriptActivation = true; try { activate(n) } finally { scriptActivation = false } } }
    }

    /** Requests from page [p]'s scripts (and default actions of taps) reach the tab through the listener (on its thread), and only while [p] is shown or loading. */
    private fun fromScript(p: Page, dropped: (() -> Unit)? = null, action: () -> Unit) {
        val guarded: () -> Unit = { val top = p.topPage; if (top === page || top === loadingPage) action() else if (dropped != null) dropped() }
        val l = listener
        if (l != null) l.onScriptAction(this, guarded) else guarded()
    }

    private fun scriptLoad(p: Page, u: String, replace: Boolean) {
        if (replace && index >= 0) { history[index] = HistoryEntry(u, u); load(u, addHistory = false, referrer = p.url) }
        else load(u, referrer = p.url)
    }

    /** pushState/replaceState or a script's fragment change: the entry's URL changes (or a new entry of the same document), no load. */
    private fun urlChanged(p: Page, u: String, replace: Boolean, state: String?, fragment: Boolean) {
        val cur = history.getOrNull(index)
        if (cur != null && cur.docId == 0) cur.docId = p.id
        if (replace && cur != null) { cur.url = u; cur.state = state }
        else if (!replace) { cur?.scrollY = lastScrollY; truncateForward(); history.add(HistoryEntry(u, p.title.ifEmpty { u }).also { it.docId = p.id; it.state = state }); index = history.size - 1 }
        if (fragment && p === page) u.substringAfter('#', "").let { f -> loader.submit { scrollToFragment(f) } }
        listener?.onUrlChanged(this)
    }

    /** history.go(n) and the back/forward buttons: within the open document no reload, the page gets popstate instead. */
    fun go(n: Int) { if (n == 0) reload() else traverse(index + n) }
    private fun traverse(to: Int) {
        val e = history.getOrNull(to) ?: return
        val cur = history.getOrNull(index)
        cur?.scrollY = lastScrollY
        val p = page
        if (!loading && e.docId != 0 && e.docId == p.id && cur?.docId == p.id) {
            index = to
            p.historyTraversed(e.url, e.state)
            listener?.onUrlChanged(this)
            val frag = e.url.substringAfter('#', "")
            if (frag.isNotEmpty()) loader.submit { scrollToFragment(frag) } else listener?.onScrollTo(this, e.scrollY)
            return
        }
        index = to; reloadCurrent()
    }

    /** Turn URL-bar input into a URL. */
    fun resolveInput(input: String): String {
        val t = input.trim()
        if (t.isEmpty()) return "about:blank"
        if (SCHEME.containsMatchIn(t) && !t.contains(' ') && (t.startsWith("http:") || t.startsWith("https:") || t.startsWith("about:") || t.startsWith("data:") || t.startsWith("file:") || t.contains("://"))) return t
        val looksLikeHost = !t.contains(' ') && (HOSTISH.matches(t) || t.startsWith("localhost") || IPV4.containsMatchIn(t))
        if (looksLikeHost) return "https://$t"
        return searchTemplate.replace("%s", URLEncoder.encode(t, "UTF-8"))
    }

    fun navigate(input: String) = load(resolveInput(input), userActivated = true)

    /**
     * Load [url]. [referrer] is the page that started it (null: the user, from the address bar), [userActivated] a navigation the user made
     * (a tap, typing; `Sec-Fetch-User`), [referrerPolicy] overrides the page's policy (`rel=noreferrer`, a link's `referrerpolicy`).
     * [localHtml] supplies one in-memory about: document on the loader thread. The supplier is never saved in history
     * or registered on the shared HTTP client, so ordinary navigations cannot trigger it.
     */
    fun load(url: String, method: String = "GET", body: ByteArray? = null, contentType: String? = null, addHistory: Boolean = true, referrer: String? = null, userActivated: Boolean = false, referrerPolicy: String? = null, localHtml: (() -> String)? = null) {
        require(localHtml == null || url.startsWith("about:"))
        // same-document fragment navigation
        val cur = history.getOrNull(index)?.url
        if (method == "GET" && cur != null && url.contains('#') && url.substringBefore('#') == cur.substringBefore('#') && addHistory && !loading) {
            val p = page
            history.getOrNull(index)?.let { if (it.docId == 0) it.docId = p.id; it.scrollY = lastScrollY }
            truncateForward(); history.add(HistoryEntry(url, p.title).also { it.docId = p.id }); index = history.size - 1
            p.fragmentNavigated(url)   // location and hashchange
            listener?.onUrlChanged(this)
            loader.submit { scrollToFragment(url.substringAfter('#')) }   // may need a layout, which waits while a page script runs: not on the caller's (UI) thread
            return
        }
        if (url.startsWith("javascript:")) return
        val scheme = url.substringBefore(':').lowercase()
        if (scheme !in setOf("http", "https", "about", "data", "file")) { listener?.onExternalUrl(this, url); return }
        history.getOrNull(index)?.scrollY = lastScrollY
        if (addHistory) { truncateForward(); history.add(HistoryEntry(url, url, 0.0, method, body, contentType)); index = history.size - 1 }
        val gen = synchronized(refreshTimer) {
            refreshTask?.cancel(false)
            refreshTask = null
            ++generation
        }
        http.prefersDark = darkMode
        val entry = history.getOrNull(index)   // the entry this load fills in
        val policy = referrerPolicy ?: if (referrer != null) page.referrerPolicy else entry?.referrerPolicy ?: ""
        if (referrer != null) { entry?.referrer = referrer; entry?.referrerPolicy = policy }
        val sentReferrer = referrer ?: entry?.referrer?.takeIf { !addHistory }
        current?.cancel(true)
        loading = true; progress = 10
        app.palladium.engine.page.Memory.note()
        listener?.onLoadStarted(this, url)
        current = loader.submit {
            var loaded: Page? = null
            var prof: app.palladium.engine.page.Profiler.Session? = null
            try {
                val t0 = System.nanoTime()
                fun since() = (System.nanoTime() - t0) / 1_000_000
                val p = newPage().also {
                    loaded = it
                    synchronized(viewportLock) {
                        it.updateViewport(deviceWidth, deviceHeight)
                        loadingPage = it
                    }
                }
                p.timing.startNanos = t0
                // private tabs: their timing line only, no samples
                p.profiling = !private
                val measure0 = platform.measurer.stats?.snapshot()
                prof = if (private) null else app.palladium.engine.page.Profiler.begin("load of").also { p.loadProfile = it }
                p.devicePixelRatio = devicePixelRatio; p.darkMode = darkMode; p.javascriptEnabled = javascriptEnabled
                // scripts run 40 -> 80 of the progress bar; the page is shown as soon as it is styled, while they run
                p.onScriptProgress = { done, total -> if (gen == generation && total > 0) progress = 40 + 40 * minOf(done, total) / total }
                p.onBeforeScripts = { if (gen == generation && showEarly(p)) p.timing.firstShownMs = since() }
                val resp: Response
                if (localHtml != null) {
                    resp = Response(url, 200, mapOf("content-type" to listOf("text/html; charset=utf-8")), localHtml().toByteArray())
                } else if (scheme == "file") {
                    val f = java.io.File(java.net.URI(url))
                    resp = Response(url, 200, mapOf("content-type" to listOf(if (f.name.endsWith(".htm") || f.name.endsWith(".html")) "text/html" else "text/plain")), f.readBytes())
                } else {
                    val headers = HashMap<String, String>(); if (contentType != null) headers["Content-Type"] = contentType
                    resp = http.fetch(Request(url, method, headers, body, sentReferrer, mode = "navigate", destination = "document", userActivated = userActivated || (!addHistory && referrer == null), referrerPolicy = policy, initiator = referrer))
                }
                p.timing.netMs = since()
                p.referrer = app.palladium.engine.net.RequestPolicy.referer(sentReferrer, url, policy) ?: ""
                if (gen != generation) return@submit
                val mt = resp.mimeType
                val disp = resp.header("content-disposition")
                val renderable = mt.isEmpty() || mt.contains("html") || mt.startsWith("text/") || mt.startsWith("image/") || mt.contains("xml") || mt == "application/json" || mt.endsWith("javascript")
                if (!renderable || (disp != null && disp.lowercase().startsWith("attachment"))) {
                    // revert history entry; hand to download manager
                    if (addHistory) { history.removeAt(index); index-- }
                    loading = false; progress = 100
                    listener?.onDownload(this, resp.url, mt, disp)
                    listener?.onLoadFinished(this)
                    return@submit
                }
                progress = 25
                // the new page is going to be parsed and to fetch its scripts and styles: the page being left stops and frees its heap first
                // (still shown until the new one is). Not earlier: a failed request or a download leaves it as it was.
                page.retire()
                p.loadResponse(resp)
                if (gen != generation) return@submit
                // the final URL (after redirects), unless the page's scripts already changed it (their pushState/replaceState edit the entries)
                entry?.let { if (p.url == resp.url) it.url = resp.url; it.title = p.title.ifEmpty { resp.url }; it.docId = p.id }
                progress = 85
                val l0 = System.nanoTime()
                p.ensureLayout()   // shown early and nothing changed since: no second full layout
                p.timing.layoutMs = (System.nanoTime() - l0) / 1_000_000
                publishPage(p, finished = true)
                p.startTimers()   // from here on its timers run in real time
                listener?.onInvalidate(this)
                val c0 = System.nanoTime()
                p.prefetchCssImages(4000)   // background images: the page is already shown, this only delays the end of the load
                p.timing.imagesMs += (System.nanoTime() - c0) / 1_000_000
                p.dirty = true
                if (gen != generation) return@submit
                loading = false; progress = 100
                platform.log(p.timing.line(since(), p.url))
                p.loadProfile = null
                for (l in app.palladium.engine.page.Profiler.end(prof, PROFILE_LOAD_MS, listOfNotNull(measure0?.let { "text: " + platform.measurer.stats!!.since(it) }, "style and layout: " + p.layoutStats.summary()))) platform.log(l)
                prof = null
                listener?.onLoadFinished(this)
                listener?.onInvalidate(this)
                scheduleMetaRefresh(p, gen)
                val frag = resp.url.substringAfter('#', "")
                if (frag.isNotEmpty()) scrollToFragment(frag)
                else history.getOrNull(index)?.let { if (it.scrollY > 0 && !addHistory) listener?.onScrollTo(this, it.scrollY) }
            } catch (e: InterruptedException) {
            } catch (e: Throwable) {
                if (gen != generation) return@submit
                loading = false; progress = 100
                // any error ends this load as a failed one (a StackOverflowError or a linkage error too: the tab must not stay "loading" for good)
                val oom = Memory.isOom(e)
                if (oom) { loaded?.let { Memory.outOfMemory(it, "the load") }; Memory.dropShared() }
                val msg = if (oom) "Not enough memory to load this page" else e.message ?: e.javaClass.simpleName
                // the error page is tiny, but with the heap full even it can fail: then the old page stays and the listener still hears of it
                try {
                    val p = newPage()
                    synchronized(viewportLock) { p.updateViewport(deviceWidth, deviceHeight) }
                    p.devicePixelRatio = devicePixelRatio
                    p.loadHtml(errorPage(url, msg), url)
                    p.layout()
                    publishPage(p, finished = true)
                } catch (e2: Throwable) { platform.log("load: the error page failed too: ${e2.javaClass.simpleName}") }
                listener?.onLoadFailed(this, url, msg)
                listener?.onInvalidate(this)
            } finally {
                app.palladium.engine.page.Profiler.end(prof, Long.MAX_VALUE); loaded?.loadProfile = null
                if (loadingPage === loaded) loadingPage = null
                loaded?.let { if (it !== page) it.shutdown() }   // abandoned (navigated away, download, error): stop its scripts and fetch threads
            }
        }
    }

    private val refreshTimer = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "palladium-refresh").also { it.isDaemon = true } }
        .also { it.removeOnCancelPolicy = true }
    /** Accessed under the timer monitor so replacement and scheduling cannot race. */
    private var refreshTask: Future<*>? = null

    /**
     * `<meta http-equiv=refresh content="N; url=...">`: after N seconds the tab loads that URL (as a replacement of the entry when N is 1 or less), unless the
     * user went elsewhere meanwhile. Google answers a script-less client this way (the `<noscript>` of its results page). A refresh without a URL is ignored.
     */
    private fun scheduleMetaRefresh(p: Page, gen: Int) {
        if (gen != generation) return
        val m = p.doc.documentElement?.descendants()?.firstOrNull { it.isHtml("meta") && it.getAttribute("http-equiv")?.trim()?.lowercase() == "refresh" && it.hasAttribute("content") } ?: return
        val r = parseMetaRefresh(m.getAttribute("content") ?: return) ?: return
        val abs = UrlUtil.resolve(p.doc.url, r.second)
        if (abs.startsWith("javascript:", ignoreCase = true)) return
        platform.log("meta refresh: to $abs in ${r.first} s")
        val pageId = p.id
        synchronized(refreshTimer) {
            if (gen != generation || refreshTimer.isShutdown) return
            refreshTask = refreshTimer.schedule({
                val shown = page
                if (shown.id == pageId && gen == generation) {
                    fromScript(shown) { if (gen == generation) load(abs, addHistory = r.first > 1.0, referrer = shown.url) }
                }
            }, (r.first * 1000).toLong(), java.util.concurrent.TimeUnit.MILLISECONDS)
        }
    }

    /**
     * Live pages: show [p] (styled, before its scripts run) in place of the old page while its load goes on, so a page with slow
     * scripts doesn't keep the old one on screen. Its scripts then run on the shown page; the load ends with a full layout as before.
     */
    private fun showEarly(p: Page): Boolean {
        progress = 35
        if (p.doc.body == null) return false
        val t0 = System.nanoTime()
        try { p.layout() } catch (e: Exception) { return false }
        p.timing.earlyLayoutMs = (System.nanoTime() - t0) / 1_000_000
        publishPage(p, finished = false)
        listener?.onInvalidate(this)
        return true
    }

    /** Scroll position of the view, reported by the UI; the page forwards changes to its scripts (scrollY, `scroll` events). */
    var lastScrollY = 0.0
        set(v) { field = v; page.scrollY = v }
    var lastScrollX = 0.0
        set(v) { field = v; page.scrollX = v }

    private fun truncateForward() { while (history.size > index + 1) history.removeAt(history.size - 1) }

    private fun errorPage(url: String, msg: String) = """<!doctype html><html><head><meta name=viewport content="width=device-width"><title>Problem loading page</title>
<style>body{font-family:sans-serif;margin:40px 24px;color:#333}h1{font-size:22px}code{background:#eee;padding:2px 4px;word-break:break-all}a{display:inline-block;margin-top:16px;padding:10px 18px;background:#1a73e8;color:#fff;text-decoration:none;border-radius:6px}</style></head>
<body><h1>Couldn't load this page</h1><p><code>${page.escape(url)}</code></p><p>${page.escape(msg)}</p><a href="${page.escape(url)}">Try again</a></body></html>"""

    fun back() { if (canGoBack) traverse(index - 1) }
    fun forward() { if (canGoForward) traverse(index + 1) }
    fun reload() = reloadCurrent()
    fun stop() { generation++; current?.cancel(true); loading = false; progress = 100; listener?.onLoadFinished(this) }
    private fun reloadCurrent() { val e = history.getOrNull(index) ?: return; load(e.url, e.method, e.body, e.contentType, addHistory = false) }

    fun scrollToFragment(frag: String) {
        val id = java.net.URLDecoder.decode(frag, "UTF-8")
        val doc = page.doc
        val target = doc.getElementById(id) ?: doc.getElementsByTagName("a").firstOrNull { it.getAttribute("name") == id }
        if (target == null) { if (id.isEmpty() || id == "top") listener?.onScrollTo(this, 0.0); return }
        val t = page.ensureLayout()
        val box = t.boxes[target] ?: return
        val (_, y) = t.layout.docPos(box)
        listener?.onScrollTo(this, y)
    }

    // ------------------------------------------------------------------ interaction
    /** The focused element (`document.activeElement`); lives on the document so that page scripts' `focus()`/`blur()` and taps agree. */
    var focused: Element?
        get() = deepFocus(page)
        set(v) { page.doc.focusedElement = v }

    /** The page (the tab's, or a frame of it) that owns [n]'s document. */
    private fun pageOf(n: app.palladium.engine.dom.Node?): Page = page.ownerOf(n) ?: page
    /** The focused element of [p]'s document, followed into the frame it is when that frame has a focused element of its own. */
    private fun deepFocus(p: Page): Element? {
        val e = p.doc.focusedElement?.takeIf { it.isConnected } ?: return null
        val inner = p.frames.forElement(e)?.page?.let { deepFocus(it) }
        return inner ?: e
    }
    /** Makes [e] (of [p]'s document) the focused element, and the frames around it focused in their parents; documents that had focus lose it. */
    private fun setFocus(p: Page, e: Element?) {
        clearFocus(page)
        if (e == null) return
        p.doc.focusedElement = e
        var f = p.frameContext
        while (f != null) { f.host.doc.focusedElement = f.element; f = f.host.frameContext }
    }
    private fun clearFocus(p: Page) { p.doc.focusedElement = null; for (c in p.frames.allContexts()) c.page?.doc?.focusedElement = null }

    /**
     * Handle a tap on [node] without waiting for page scripts: they get the click first, and its default action (follow a link,
     * toggle a control, focus a field) runs when they answer, through [TabListener.onScriptAction] (the app's UI thread), unless
     * a listener called preventDefault or the tab moved to another page meanwhile. [done] then gets true if the tap was handled.
     */
    fun click(node: Node?, at: String = "", done: ((Boolean) -> Unit)? = null) {
        val p = pageOf(node)
        p.markActivated()
        val v = p.doc.renderVersion
        val target = try { tapTarget(node) } catch (e: Exception) { "? ($e)" }
        val handlers = java.util.concurrent.atomic.AtomicReference("?")
        // one `tap:` line per tap: where it landed, what the page's handlers did, what the default action did
        fun report(def: String) { platform.log("tap: " + (if (at.isEmpty()) "" else "$at ") + "→ $target | handlers: ${handlers.get()} | default: $def") }
        p.dispatchClickAsync(node, { handlers.set(it) }) { prevented ->
            fromScript(p, { report("dropped (page no longer shown)") }) {
                try {
                    if (p.doc.renderVersion != v) relayout()
                    defaultNote = "nothing (no link or control)"
                    val handled = if (prevented) { defaultNote = "none (preventDefault)"; true } else activate(node)
                    report(defaultNote)
                    done?.invoke(handled)
                } catch (e: Exception) { platform.log("tap: default action failed: ${e.javaClass.simpleName}: ${e.message}"); throw e }
            }
        }
    }

    /** The policy a link asks for: `rel=noreferrer` sends none, else its own `referrerpolicy` attribute; null leaves the page's policy. */
    private fun linkReferrerPolicy(a: Element): String? =
        if (a.getAttribute("rel")?.lowercase()?.split(Regex("\\s+"))?.contains("noreferrer") == true) "no-referrer"
        else app.palladium.engine.net.RequestPolicy.parsePolicy(a.getAttribute("referrerpolicy")).ifEmpty { null }

    /** What the last [activate] did, in words for the `tap:` line. */
    private var defaultNote = ""

    /** The tapped element for the `tap:` line: tag, id, class and, for a link, where it goes; otherwise its position and size (an overlay shows up here). */
    private fun tapTarget(node: Node?): String {
        var e: Node? = node; while (e != null && e !is Element) e = e.parent
        val el = e as? Element ?: return "no element"
        var a: Node? = el; while (a != null && !(a is Element && a.isHtml("a", "area") && a.hasAttribute("href"))) a = a.parent
        val sb = StringBuilder("<").append(el.localName)
        el.getAttribute("id")?.takeIf { it.isNotEmpty() }?.let { sb.append(" id=").append(it.take(30)) }
        el.getAttribute("class")?.takeIf { it.isNotEmpty() }?.let { sb.append(" class=").append(it.take(40).replace(' ', '.')) }
        if (a is Element) { if (a !== el) sb.append("> in <a"); sb.append(" href=").append((a.getAttribute("href") ?: "").let { h -> if (h.startsWith("#")) h.take(60) else LogUrl.plain(h) }) }   // a fragment-only link shows its fragment (plain() cuts it off)
        sb.append('>')
        if (a == null) {
            val t = page.tree
            val st = t?.styles?.get(el); val b = t?.boxes?.get(el)
            if (st != null) sb.append(' ').append(st.position)
            if (b != null) sb.append(' ').append(b.w.toInt()).append('x').append(b.h.toInt())
        }
        return sb.toString()
    }

    /** The default action of a tap on [node]; true if it did something (navigation, control interaction). */
    private fun activate(node: Node?): Boolean {
        if (mediaTap(node)) return true
        var n: Node? = node
        var label: Element? = null
        while (n != null) {
            if (n is Element) {
                when {
                    n.isHtml("a", "area") && n.hasAttribute("href") -> {
                        val href = n.getAttribute("href")!!.trim()
                        if (href.startsWith("javascript:")) { defaultNote = "none (javascript: link)"; return false }
                        val op = pageOf(n)
                        val abs = UrlUtil.resolve(op.doc.url, href)
                        val target = n.getAttribute("target")
                        if (n.hasAttribute("download")) { defaultNote = "download ${LogUrl.plain(abs)}"; listener?.onDownload(this, abs, "", "attachment"); return true }
                        val frame = if (target == "_blank") null else op.navigationTarget(target)
                        if (frame == null && target != "_blank" && op.parentPage != null && !op.mayNavigateTop(true)) { defaultNote = "none (a sandboxed frame may not navigate the page)"; return true }
                        if (target == "_blank") { defaultNote = "open in new tab ${LogUrl.plain(abs)}"; listener?.onOpenInNewTab(this, abs) }
                        else if (frame != null) { defaultNote = "navigate frame ${LogUrl.plain(abs)}"; frame.navigate(abs) }
                        else {
                            val sameDoc = abs.contains('#') && abs.substringBefore('#') == url.substringBefore('#')
                            defaultNote = (if (sameDoc) "fragment of this page " else "navigate ") + LogUrl.plain(abs) + (if (loading && !sameDoc) " (cancels the load in progress)" else "")
                            load(abs, referrer = page.url, userActivated = !scriptActivation, referrerPolicy = linkReferrerPolicy(n))
                        }
                        return true
                    }
                    n.isHtml("label") -> { label = n }
                    n.isHtml("input") -> return activateInput(n)
                    n.isHtml("textarea") -> { defaultNote = "focus text area"; if (!scriptActivation) focus(n); return true }
                    n.isHtml("select") -> { defaultNote = "select"; if (!n.hasAttribute("disabled")) listener?.onSelectRequested(this, n); return true }
                    n.isHtml("button") -> {
                        defaultNote = "button"
                        if (n.hasAttribute("disabled")) { defaultNote = "none (button disabled)"; return true }
                        val type = (n.getAttribute("type") ?: "submit").lowercase()
                        val form = Forms.formOf(n)
                        if (type == "submit" && form != null) { defaultNote = "submit form"; submit(form, n); return true }
                        if (type == "reset" && form != null) { Forms.reset(form); invalidate(); return true }
                        return false
                    }
                    n.isHtml("summary") && (n.parent as? Element)?.isHtml("details") == true -> {
                        val d = n.parent as Element
                        defaultNote = "toggle details"
                        if (d.hasAttribute("open")) d.removeAttribute("open") else d.setAttribute("open", "")
                        relayout(); return true
                    }
                }
            }
            n = n.parent
        }
        label?.let { l ->
            val forId = l.getAttribute("for")
            val ctl = if (forId != null) (l.document ?: page.doc).getElementById(forId) else l.descendants().firstOrNull { it.isHtml("input", "select", "textarea") }
            if (ctl != null) { defaultNote = "label: tap its control"; click(ctl); return true }
        }
        if (focused != null) focus(null)
        return false
    }

    /** A tap on a `<video controls>` / `<audio controls>`: the control under the finger (the hit test noted which) or, on the picture, play and pause. */
    private fun mediaTap(node: Node?): Boolean {
        val e = node as? Element ?: return false
        if (!e.isHtml("video", "audio") || !e.hasAttribute("controls")) return false
        val p = pageOf(node)
        val hit = p.lastControlHit?.takeIf { it.element === e && System.currentTimeMillis() - it.at < 3000 }
        p.lastControlHit = null
        val st = p.media()?.stateFor(e) ?: return false
        val kind = hit?.kind ?: app.palladium.engine.media.MediaControls.Kind.SURFACE
        defaultNote = "media control $kind"
        when (kind) {
            app.palladium.engine.media.MediaControls.Kind.PLAY, app.palladium.engine.media.MediaControls.Kind.SURFACE -> st.togglePlay()
            app.palladium.engine.media.MediaControls.Kind.MUTE -> st.setMuted(!st.muted)
            app.palladium.engine.media.MediaControls.Kind.SEEK -> { val d = st.duration; if (d.isFinite() && hit != null) st.setCurrentTime(hit.fraction * d) }
        }
        p.requestRepaint()
        return true
    }

    private fun activateInput(e: Element): Boolean {
        defaultNote = "input ${Forms.inputType(e)}"
        if (e.hasAttribute("disabled")) { defaultNote = "none (input disabled)"; return true }
        when (Forms.inputType(e)) {
            "checkbox" -> { e.checked = !Forms.isChecked(e); relayout() }   // :checked rules restyle
            "radio" -> {
                val name = e.getAttribute("name")
                val form = Forms.formOf(e)
                val group = (form?.let { Forms.controls(it) } ?: (e.document ?: page.doc).documentElement?.descendants()?.toList() ?: emptyList()).filter { it.isHtml("input") && Forms.inputType(it) == "radio" && it.getAttribute("name") == name && name != null }
                for (r in group) r.checked = false
                e.checked = true; relayout()
            }
            "submit", "image" -> Forms.formOf(e)?.let { submit(it, e) }
            "reset" -> Forms.formOf(e)?.let { Forms.reset(it); invalidate() }
            "button", "hidden", "file", "range", "color" -> {}
            else -> if (!scriptActivation) focus(e)
        }
        return true
    }

    /** True while [activate] runs for a script's `click()`: it must not open the keyboard (browsers focus only on a user's tap). */
    private var scriptActivation = false

    /** The focused text field's value when it got focus, for the `change` event when it loses focus. */
    private var valueAtFocus: Pair<Element, String>? = null

    fun focus(e: Element?) {
        val old = focused
        setFocus(if (e != null) pageOf(e) else page, e)
        listener?.onFocusInput(this, e)
        invalidate()
        if (old !== e) {
            old?.let { fireChange(it) }
            valueAtFocus = if (e != null && e.isHtml("input", "textarea")) e to Forms.value(e) else null
            val po = old?.let { pageOf(it) }; val pn = e?.let { pageOf(it) }
            // a focus move between two documents is two events in two realms: blur in the old one, focus in the new one
            if (po != null && pn != null && po !== pn) {
                po.dispatchAsync("focus handler", true, null, { }, INPUT_QUEUE_MS) { h -> h.hub.focusMoved(old, null, trusted = true); false }
                pn.dispatchAsync("focus handler", true, null, { }, INPUT_QUEUE_MS) { h -> h.hub.focusMoved(null, e, trusted = true); false }
            } else (pn ?: po ?: page).dispatchAsync("focus handler", true, null, { }, INPUT_QUEUE_MS) { h -> h.hub.focusMoved(old, e, trusted = true); false }
        }
    }

    /** `change` for a text field whose value differs from when it got focus (on losing focus or Enter). */
    private fun fireChange(e: Element) {
        val v = valueAtFocus ?: return
        if (v.first !== e) return
        val now = Forms.value(e)
        valueAtFocus = e to now
        if (now != v.second) pageOf(e).dispatchAsync("change handler", true, null, { }, INPUT_QUEUE_MS) { h -> h.hub.simple("change", e, trusted = true); false }
    }

    fun setValue(e: Element, v: String) { e.formValue = v; invalidate() }

    /** The user changed [e]'s text to [text] (typing, deleting, pasting): the value follows and the page gets an `input` event. */
    fun userInput(e: Element, text: String, inputType: String = "insertText", data: String? = null) {
        if (e.formValue == text || (e.formValue == null && Forms.value(e) == text)) return
        e.formValue = text
        e.document?.formStateChanged(e, looks = true)
        invalidate()
        pageOf(e).dispatchAsync("input handler", true, null, { }, INPUT_QUEUE_MS) { h -> h.hub.input(e, inputType, data, trusted = true); false }
    }

    /**
     * A key the user pressed in [e] ([key] "Enter", ...): `keydown` and `keypress` go to the page, and [done] (on the tab's thread) gets true if a
     * listener prevented them; then `keyup` follows. A page without scripts answers false at once.
     */
    fun pressKey(e: Element, key: String, code: String, keyCode: Int, done: (prevented: Boolean) -> Unit) {
        val p = pageOf(e)
        p.dispatchAsync("key handler", true, null, { prevented ->
            fromScript(p) { done(prevented); p.dispatchAsync("key handler", true, null, { }, INPUT_QUEUE_MS) { h -> h.hub.key("keyup", e, key, code, keyCode, trusted = true); false } }
        }, INPUT_QUEUE_MS) { h -> val d = h.hub.key("keydown", e, key, code, keyCode, trusted = true); val k = if (key == "Enter") h.hub.key("keypress", e, key, code, keyCode, trusted = true) else false; d || k }
    }

    /**
     * Enter in the focused field [e]: the page sees the key first; unless it prevented it, a text field submits its form (as a click on the form's
     * submit button) and a text area gets a line break from [newline]. Also what the self-test's `key` action does.
     */
    fun pressEnter(e: Element, newline: (() -> Unit)? = null) {
        pressKey(e, "Enter", "Enter", 13) { prevented ->
            if (!prevented) {
                if (e.isHtml("textarea")) newline?.invoke() else { fireChange(e); submitFrom(e) }
            }
        }
    }

    /** Typing without a keyboard (the self-test): focus [e] (events, no editor) and set its text, as if typed. */
    fun typeInto(e: Element, text: String) {
        val old = focused
        if (old !== e) { old?.let { fireChange(it) }; setFocus(pageOf(e), e); valueAtFocus = e to Forms.value(e); pageOf(e).dispatchAsync("focus handler", true, null, { }, INPUT_QUEUE_MS) { h -> h.hub.focusMoved(old?.takeIf { pageOf(it) === pageOf(e) }, e, trusted = true); false } }
        userInput(e, text, "insertText", text)
    }

    /** Implicit submission (Enter in a text field): a click on the form's default button if it has one, else the form is submitted when it has a single text field. */
    fun submitFrom(e: Element) {
        val form = Forms.formOf(e) ?: return
        val controls = Forms.controls(form)
        val button = controls.firstOrNull { (it.isHtml("button") && (it.getAttribute("type") ?: "submit").lowercase() == "submit") || (it.isHtml("input") && Forms.inputType(it) in setOf("submit", "image")) }
        if (button != null) { if (!button.hasAttribute("disabled")) click(button, "[enter in field]") }
        else if (controls.count { it.isHtml("input") && Forms.inputType(it) in setOf("text", "search", "email", "url", "tel", "password", "number") } <= 1) submit(form, null)
    }

    /** The user submitted [form] (a tap on a submit button): constraint validation, then the page's `submit` event, and unless it was cancelled the form is sent. */
    fun submit(form: Element, submitter: Element?) {
        val p = pageOf(form)
        if (!form.hasAttribute("novalidate") && submitter?.hasAttribute("formnovalidate") != true) {
            val bad = app.palladium.engine.js.dom.FormApis.invalidControls(form)
            if (bad.isNotEmpty()) { platform.log("form: not submitted, ${bad.size} required field(s) empty"); focus(bad.first()); return }
        }
        p.dispatchAsync("submit handler", true, null, { prevented -> fromScript(p) { if (!prevented) performSubmit(form, submitter, userActivated = true) else platform.log("form: submit event cancelled by the page") } }) { h -> !h.hub.submit(form, submitter, trusted = true) }
    }

    /** Send [form] (no `submit` event: that was fired already, or this is `form.submit()`). */
    private fun performSubmit(form: Element, submitter: Element?, userActivated: Boolean = false) {
        val op = pageOf(form)
        val s = Forms.submission(form, submitter, op.doc.url) ?: return
        if (focused != null) focus(null)
        op.navigationTarget(s.target)?.let { it.navigate(s.url, s.method, s.body, s.contentType); return }
        if (s.target == "_blank") { listener?.onOpenInNewTab(this, s.url); return }
        load(s.url, s.method, s.body, s.contentType, referrer = page.url, userActivated = userActivated)
    }

    fun selectOption(sel: Element, index: Int) { sel.selectedIndex = index; relayout() }

    fun invalidate() { listener?.onInvalidate(this) }
    fun relayout() { page.dirty = true; listener?.onInvalidate(this) }

    fun close() {
        Memory.unregister(this)
        synchronized(refreshTimer) {
            generation++
            refreshTask?.cancel(false)
            refreshTask = null
            refreshTimer.shutdownNow()
        }
        current?.cancel(true)
        loader.shutdownNow()
        page.shutdown()
    }
    private companion object {
        /** Loads at least this slow get a profile in the log. */ const val PROFILE_LOAD_MS = 2000L
        private val REFRESH = Regex("""^\s*(\d+(?:\.\d*)?|\.\d+)\s*[;,]\s*(?:url\s*=\s*)?(['"]?)(.*?)\2\s*$""", RegexOption.IGNORE_CASE)
        /** (delay in seconds, url) of a refresh `content` value, or null if it has no URL. */
        fun parseMetaRefresh(content: String): Pair<Double, String>? { val m = REFRESH.find(content.trim()) ?: return null; val u = m.groupValues[3].trim(); return if (u.isEmpty()) null else (m.groupValues[1].toDoubleOrNull() ?: return null) to u }
        /** How long typing, keys and focus changes wait for a busy page before they are dropped (a tap is dropped after 300 ms; a typed letter must not be). */ const val INPUT_QUEUE_MS = 20_000L
    }
}

private val SCHEME = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:")
private val HOSTISH = Regex("^[^\\s/]+\\.[a-zA-Z]{2,}(:\\d+)?(/.*)?$")
private val IPV4 = Regex("^\\d+\\.\\d+\\.\\d+\\.\\d+")
