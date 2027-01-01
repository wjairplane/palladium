package app.palladium.engine.media

import app.palladium.engine.dom.Element
import app.palladium.engine.layout.UrlUtil
import app.palladium.engine.page.Page
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * A media element as its [MediaElementState] sees it. The state holds the element strongly (no weak references: see NOTES-memory.md); an element
 * that stays out of the document is let go by the manager's sweep ([MediaManager.sweep]), and every state with the page.
 */
class ElementOwner(val element: Element) : MediaOwner {
    override val isVideo = element.isHtml("video")
    override fun attr(name: String): String? = element.getAttribute(name)
    override fun sources(): List<SourceRef> = element.childElements.filter { it.isHtml("source") }.map { SourceRef(it.getAttribute("src"), it.getAttribute("type"), it) }
    override val connected: Boolean get() = element.isConnected
}

/**
 * The media elements of one page (see NOTES-media.md): their states, the platform players they own, MediaSource objects, the timers, and what
 * the painter and the tab ask for (frames to draw, taps on controls). Everything is released with the page ([releaseAll]).
 */
class MediaManager(private val page: Page, override val platform: MediaPlatform) : MediaEnv {
    override val support = MediaSupport(platform)
    private val states = java.util.IdentityHashMap<Element, MediaElementState>()
    private val all = java.util.concurrent.CopyOnWriteArrayList<MediaElementState>()
    // threads only once a page really has a media element or a MediaSource (every frame of a page has a manager)
    private var timerThread: ScheduledThreadPoolExecutor? = null
    private val timer: ScheduledThreadPoolExecutor get() = synchronized(this) {
        if (closed) throw java.util.concurrent.RejectedExecutionException("closed")
        timerThread ?: ScheduledThreadPoolExecutor(1) { r -> Thread(r, "palladium-media").also { it.isDaemon = true } }.also {
            it.removeOnCancelPolicy = true
            it.scheduleWithFixedDelay({ try { sweep() } catch (e: Throwable) {} }, SWEEP_MS, SWEEP_MS, TimeUnit.MILLISECONDS)
            timerThread = it
        }
    }
    private val mediaSources = HashMap<Int, MseMediaSource>()
    private val urlToSource = java.util.concurrent.ConcurrentHashMap<String, Int>()
    private var nextMs = 1

    /** Lets go of the states of elements that have been out of the document for a while (their players went at 5 s). */
    private fun sweep() {
        val now = System.currentTimeMillis()
        val gone = ArrayList<MediaElementState>()
        for (s in all) {
            val o = s.owner as? ElementOwner ?: continue
            if (o.connected) { s.detachedSince = 0L; continue }
            if (s.detachedSince == 0L) { s.detachedSince = now; continue }
            if (now - s.detachedSince > SWEEP_RELEASE_MS) gone.add(s)
        }
        for (s in gone) { s.release("removed from the document"); all.remove(s); synchronized(states) { states.remove((s.owner as ElementOwner).element) } }
    }
    private var nextLabel = 1
    @Volatile private var closed = false
    private val active = java.util.ArrayList<MediaElementState>()
    /** The script side of MediaSource wants to hear about SourceBuffer work: (kind, id, detail), called on the script thread. */
    @Volatile var mseSink: ((String, Int, String?) -> Unit)? = null
    /** Fires an event at an element on the script thread (set by the page's script runner). */
    @Volatile var eventPoster: ((Element, String) -> Unit)? = null
    /** Runs a task on the script thread. */
    @Volatile var taskPoster: ((() -> Unit) -> Unit)? = null

    override fun now(): Long = System.currentTimeMillis()
    override fun post(task: () -> Unit) { val p = taskPoster; if (p != null) p(task) else try { timer.execute(task) } catch (e: java.util.concurrent.RejectedExecutionException) {} }
    override fun after(ms: Long, task: () -> Unit): () -> Unit {
        val f = try { timer.schedule({ try { task() } catch (e: Throwable) { page.platform.log("media: timer failed: $e") } }, ms, TimeUnit.MILLISECONDS) } catch (e: java.util.concurrent.RejectedExecutionException) { return {} }
        return { f.cancel(false) }
    }
    override fun fire(s: MediaElementState, type: String, target: Any?) {
        val owner = s.owner as? ElementOwner ?: return
        val el = (target as? Element) ?: owner.element
        eventPoster?.invoke(el, type)
    }
    override fun log(line: String) { page.platform.log(line) }
    override fun repaint() { page.requestRepaint() }
    override fun relayout() { page.mediaLayoutVersion++; page.scriptsChanged(true) }
    override fun userActivated(): Boolean {
        var p: Page? = page
        while (p != null) { if (p.lastActivationMs != 0L) return true; p = p.parentPage }
        return false
    }
    override fun resolve(url: String): String = UrlUtil.resolve(page.doc.url, url)

    override fun mediaSourceFor(url: String): MseMediaSource? = urlToSource[url]?.let { synchronized(mediaSources) { mediaSources[it] } }

    override fun open(url: String, preloadMetadataOnly: Boolean, done: (OpenResult) -> Unit) {
        val ms = mediaSourceFor(url)
        if (ms != null) {
            ms.readyState = "open"
            val id = ms.id
            post { mseSink?.invoke("sourceopen", id, null) }
            done(OpenResult(PlayerSource.Stream(ms)))
            return
        }
        if (url.startsWith("blob:") && ms == null && page.http.blobs.response(url) == null) { done(OpenResult(null, "the blob: URL does not exist or was revoked")); return }
        try {
            page.submitFetch {
                try {
                    val src = HttpRangeSource.open(page.http, url, page.url, page.referrerPolicy, "video")
                    val ct = src.contentType.substringBefore(';').trim().lowercase()
                    val head = ByteArray(32); val n = src.read(0, head, 0, 32)
                    val text = String(head, 0, maxOf(0, n), Charsets.ISO_8859_1).trimStart().lowercase()
                    if (ct.startsWith("text/") || ct.contains("html") || ct == "application/json" || text.startsWith("<!doctype") || text.startsWith("<html") || text.startsWith("<?xml")) {
                        src.close(); done(OpenResult(null, "the server sent ${ct.ifEmpty { "text" }} (a page), not media")); return@submitFetch
                    }
                    src.prefetch(0, if (preloadMetadataOnly) HttpRangeSource.BLOCK else PLAYBACK_PREFETCH_BYTES)
                    val mime = src.contentType.substringBefore(';').trim().lowercase().ifEmpty { guessMime(url) }
                    done(OpenResult(PlayerSource.Progressive(src, mime)))
                } catch (e: Exception) { done(OpenResult(null, "${e.javaClass.simpleName}: ${e.message}")) }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) { done(OpenResult(null, "the page is closing")) }
    }

    override fun playerChanged(s: MediaElementState, active: Boolean) {
        val victim: MediaElementState?
        synchronized(this.active) {
            this.active.remove(s)
            if (active) this.active.add(s)
            victim = if (active && this.active.size > MAX_PLAYERS) this.active.firstOrNull { it !== s && it.paused } ?: this.active.firstOrNull { it !== s } else null
            victim?.let { this.active.remove(it) }   // out of the list now, so the next newcomer picks another
        }
        // never from inside the lock of [s]: the victim has its own
        if (victim != null) try { timer.execute { victim.releasePlayer("more than $MAX_PLAYERS players on the page") } } catch (e: java.util.concurrent.RejectedExecutionException) {}
    }

    private fun guessMime(u: String) = when (u.substringBefore('?').substringBefore('#').substringAfterLast('.').lowercase()) {
        "mp4", "m4v" -> "video/mp4"; "m4a" -> "audio/mp4"; "webm" -> "video/webm"; "mp3" -> "audio/mpeg"; "ogg", "oga" -> "audio/ogg"; "ogv" -> "video/ogg"
        "wav" -> "audio/wav"; "aac" -> "audio/aac"; "flac" -> "audio/flac"; "opus" -> "audio/opus"; "3gp" -> "video/3gpp"; "mkv" -> "video/x-matroska"; else -> ""
    }

    // ------------------------------------------------------------------ elements
    /** The state of [e], made (and loading, if it has a source) when [create]. */
    fun stateFor(e: Element, create: Boolean = true): MediaElementState? {
        synchronized(states) { states[e]?.let { return it } }
        if (!create || closed || !e.isHtml("video", "audio")) return null
        val s: MediaElementState
        synchronized(states) {
            states[e]?.let { return it }
            s = MediaElementState(this, ElementOwner(e), "#${nextLabel++}")
            states[e] = s; all.add(s)
        }
        log("media: ${s.label} element created <${e.localName}> src=${MediaElementState.shortUrl(e.getAttribute("src") ?: "-")} preload=${e.getAttribute("preload") ?: "-"} autoplay=${e.hasAttribute("autoplay")} muted=${e.hasAttribute("muted")} controls=${e.hasAttribute("controls")}")
        if (e.getAttribute("src") != null || e.childElements.any { it.isHtml("source") }) s.sourceChanged(false)
        return s
    }

    /** The page's script changed [e]'s `src`, or put a `<source>` into a media element. */
    fun sourceChanged(e: Element, fromSourceChild: Boolean) {
        val m = if (fromSourceChild) e.parent as? Element else e
        if (m == null || !m.isHtml("video", "audio")) return
        val existing = synchronized(states) { states[m] }
        if (existing == null) { stateFor(m); return }
        existing.sourceChanged(fromSourceChild)
    }

    /** The newest frame of [e] and whether the element has (or shows) video: used by the painter. */
    fun frameOf(e: Element): VideoFrame? = stateFor(e)?.frame()

    // ------------------------------------------------------------------ MediaSource
    fun newMediaSource(): MseMediaSource = synchronized(mediaSources) { MseMediaSource(nextMs++).also { mediaSources[it.id] = it } }
    fun mediaSource(id: Int): MseMediaSource? = synchronized(mediaSources) { mediaSources[id] }
    fun registerUrl(url: String, msId: Int) { urlToSource[url] = msId }
    fun revokeUrl(url: String) { urlToSource.remove(url) }

    private var mseExecutor: java.util.concurrent.ExecutorService? = null
    private val mseThread: java.util.concurrent.ExecutorService get() = synchronized(this) {
        if (closed) throw java.util.concurrent.RejectedExecutionException("closed")
        mseExecutor ?: java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "palladium-mse").also { it.isDaemon = true } }.also { mseExecutor = it }
    }
    /** Runs a SourceBuffer's work (parsing an append) off the script thread, one after another. */
    fun mseWork(task: () -> Unit) { try { mseThread.execute { try { task() } catch (e: Throwable) { page.platform.log("media: mse work failed: $e") } } } catch (e: java.util.concurrent.RejectedExecutionException) {} }

    // ------------------------------------------------------------------ app and page
    /** The app went to the background or came back. Sound stops in the background. */
    fun appVisible(v: Boolean) {
        platform.appVisible(v)
        if (!v) for (s in all) s.pauseForBackground()
    }
    fun pauseAll() = appVisible(false)

    /** One line per element that still has a player, for the diagnostics. */
    fun describe(): List<String> = all.filter { it.hasPlayer }.map { "${it.label} ${MediaElementState.shortUrl(it.currentSrc)} paused=${it.paused}" }

    fun releaseAll(why: String) {
        if (closed) return
        closed = true
        for (s in all) s.release(why)
        all.clear()
        synchronized(states) { states.clear() }
        synchronized(mediaSources) { mediaSources.values.forEach { it.readyState = "closed" }; mediaSources.clear() }
        urlToSource.clear()
        mseSink = null; eventPoster = null; taskPoster = null
        synchronized(this) { timerThread?.shutdownNow(); mseExecutor?.shutdownNow() }
    }

    companion object { const val MAX_PLAYERS = 4; const val SWEEP_MS = 3000L; const val SWEEP_RELEASE_MS = 10_000L }
}
