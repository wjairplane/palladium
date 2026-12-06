package app.palladium.engine.page

import app.palladium.engine.css.*
import app.palladium.engine.dom.Element
import app.palladium.engine.dom.Node
import app.palladium.engine.js.Realm
import app.palladium.engine.js.dom.ScriptLayout
import app.palladium.engine.js.dom.ScriptLayoutEvents
import app.palladium.engine.layout.*
import app.palladium.engine.paint.PaintOptions
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

/**
 * Gives a page's scripts layout geometry and the page environment (forced synchronous layout).
 *
 * Threads: scripts run on the "palladium-js" thread, the host lays the page out on its own thread. Both go through
 * [Page.layout]'s monitor, and every layout builds a fresh [RenderTree] (never mutating one a painter may be reading),
 * so no layout state is written by two threads. A script read uses the page's own tree when it is current; otherwise it builds
 * a private one for the current DOM, cached until the DOM version changes (no relayout per read). That private layout
 * never starts image downloads (it only uses images already loaded) and never touches `page.tree`/`dirty`, so the page's
 * own first layout still waits for its images as before.
 * Stylesheets: the page's linked sheets were fetched before the first script ran; later `<style>` edits are re-parsed, linked
 * sheets added by script are used once the page itself has fetched them.
 * Budget: a private layout is not script time, but the script's budget and [Page.stopScripts] are checked before each one, so
 * a loop that mutates and measures (layout thrashing) is stopped like any other runaway script.
 * [postTask] runs a task on the script thread as an event; [repaint] asks for a redraw without relayout (a scrolled box).
 */
class PageLayout(private val page: Page, private val postTask: (() -> Unit) -> Unit, private val repaint: () -> Unit) : ScriptLayout {
    override var events: ScriptLayoutEvents? = null
    /** How many private layouts scripts have caused (a diagnostic: reads between mutations must not add to it). */
    @Volatile var layouts = 0; private set
    /** Their total time. */
    @Volatile var layoutNanos = 0L; private set
    private var cache: RenderTree? = null
    /** Scripts' style passes: their sheet list follows the DOM, the page's own is a snapshot, so each keeps its own (see [StyleCache]). */
    private val styleCache = StyleCache()
    private var cacheVersion = -1
    private var cacheFonts = -1
    private var cacheKey = ""
    private val noImages = object : Resources { override fun image(url: String): ImageInfo? = page.images[url] as? ImageInfo }
    private val scrollPending = AtomicBoolean(); private val envPending = AtomicBoolean(); private val boxesPending = AtomicBoolean()
    private val scrolledBoxes: MutableSet<Element> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    override fun env(): Env = page.env()
    override val screenWidth get() = page.deviceWidth
    override val screenHeight get() = page.deviceHeight
    override val scrollX get() = page.scrollX
    override val scrollY get() = page.scrollY

    override fun tree(): RenderTree? = synchronized(page.monitor) {
        val doc = page.doc
        val env = page.env()
        val key = key(env)
        // the page's own tree when it is current: same DOM, same environment (a rotation may not have marked it dirty yet)
        page.tree?.let { if ((!page.dirty || page.treeStillCurrent()) && page.layoutDocVersion == doc.renderVersion && it.doc === doc && key(it.engine.env) == key) return it }
        val fv = page.fontSet.loadVersion.get()
        cache?.let { if (cacheVersion == doc.renderVersion && cacheKey == key && cacheFonts == fv && it.doc === doc) return it }
        Realm.currentOrNull()?.checkInterrupt()
        val v = doc.renderVersion
        val t0 = System.nanoTime()
        val sh = sheets()
        val scoped = page.scopedSheets()
        noteFeatures(doc, if (scoped.isEmpty()) sh else sh + scoped.map { it.sheet to it.media })
        val t = try { page.profiledLayout("script's forced layout") { Pipeline.layout(doc, page.layoutWidth, page.layoutHeight, page.measurer, noImages, env, sh, useEmbedded = false, styleCache, page.layoutStats, scoped) } }
            catch (e: Exception) { page.platform.log("js: layout for script failed: $e"); return null }
            finally { Realm.currentOrNull()?.excludeTime(System.nanoTime() - t0) }
        cache = t; cacheVersion = v; cacheKey = key; cacheFonts = fv; layouts++; layoutNanos += System.nanoTime() - t0
        t
    }

    private val seenSheets = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Stylesheet, Boolean>())
    private val classes = HashSet<String>(); private val attributes = HashSet<String>(); private var attrFunction = false; private var usesEmpty = false
    /** Collect what the sheets' selectors mention (each sheet once) into the document's [app.palladium.engine.dom.StyleFeatures]. */
    private fun noteFeatures(doc: app.palladium.engine.dom.Document, sh: List<Pair<Stylesheet, String>>) {
        var changed = doc.styleFeatures == null
        fun sel(x: Selector) { for (c in x.compounds) for (p in c.parts) when (p) {
            is Simple.Class -> classes.add(p.cls)
            is Simple.Attr -> attributes.add(p.name.lowercase())
            is Simple.Pseudo -> { if (p.name == "empty") usesEmpty = true; p.inner?.forEach { sel(it) } }
            else -> {}
        } }
        fun rules(l: List<Rule>) { for (r in l) when (r) {
            is StyleRule -> { r.selectors.forEach { sel(it) }; if (r.decls.any { it.value.contains("attr(") }) attrFunction = true }
            is MediaRule -> rules(r.rules); is SupportsRule -> rules(r.rules); is LayerRule -> rules(r.rules)
            else -> {}
        } }
        for (s in listOf(UserAgent.sheet, UserAgent.quirksSheet) + sh.map { it.first }) if (seenSheets.add(s)) { rules(s.rules); changed = true }
        if (changed) doc.styleFeatures = app.palladium.engine.dom.StyleFeatures(HashSet(classes), HashSet(attributes), attrFunction, usesEmpty)
    }

    /** The document's stylesheets right now: `<style>` text (re-parsed only when it changed) and linked sheets the page has fetched. */
    private fun sheets(): List<Pair<Stylesheet, String>> {
        val out = ArrayList<Pair<Stylesheet, String>>()
        fun parse(text: String) = page.parsedStyle(text)
        if (page.javascriptEnabled) out.add(parse(NOSCRIPT) to "")
        val root = page.doc.documentElement ?: return out
        for (e in sequenceOf(root) + root.descendants()) {
            if (e.isHtml("style")) out.add(parse(e.textContent) to (e.getAttribute("media") ?: ""))
            else if (e.isHtml("link")) {
                val rel = (e.getAttribute("rel") ?: "").lowercase().let { Scan.splitWs(it) }
                if ("stylesheet" !in rel || "alternate" in rel || e.hasAttribute("disabled")) continue
                val href = e.getAttribute("href") ?: continue
                page.cssCache[UrlUtil.resolve(page.doc.url, href.trim())]?.let { out.add(it to (e.getAttribute("media") ?: "")) }
            }
        }
        out.addAll(page.adoptedDocSheets())
        return out
    }

    override fun scrollRange(): Pair<Double, Double> {
        val env = page.env()
        val r = tree()?.root ?: return 0.0 to 0.0
        return max(0.0, max(r.scrollW, r.w) - env.vw) to max(0.0, max(r.scrollH, r.h) - env.vh)
    }

    override fun scrollTo(x: Double, y: Double) {
        val (mx, my) = scrollRange()
        val cx = x.coerceIn(0.0, mx); val cy = y.coerceIn(0.0, my)
        page.scrollX = cx; page.scrollY = cy        // visible to the script at once; fires `scroll` if it changed
        page.onScrollRequest?.invoke(cx, cy)
    }

    override fun invalidate() = repaint()

    override fun hitTest(x: Double, y: Double): Node? {
        val t = tree() ?: return null
        val env = page.env()
        return page.hitTestTree(t, x, y, PaintOptions(page.scrollX, page.scrollY, env.vw, env.vh), intoFrames = false)
    }

    override fun post(task: () -> Unit) = postTask(task)

    // Called from the host's threads. Several changes before the script thread gets to run collapse into one event
    // (about one per frame while scrolling, as in browsers).
    fun scrolled() { if (scrollPending.compareAndSet(false, true)) post { scrollPending.set(false); events?.scrolled() } }
    fun environmentChanged() { if (envPending.compareAndSet(false, true)) post { envPending.set(false); events?.environmentChanged() } }
    override fun boxScrolled(e: Element) {
        scrolledBoxes.add(e)
        if (boxesPending.compareAndSet(false, true)) post { boxesPending.set(false); val l = ArrayList<Element>(); for (b in scrolledBoxes) l.add(b); scrolledBoxes.removeAll(l.toSet()); events?.boxesScrolled(l) }
    }

    internal companion object {
        const val NOSCRIPT = "noscript { display: none !important }"
        fun key(e: Env) = "${e.vw}x${e.vh}/${e.darkMode}/${e.resolution}/${e.deviceW}x${e.deviceH}"
    }
}
