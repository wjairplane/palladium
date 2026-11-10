package app.palladium.engine.page

import app.palladium.engine.css.*
import app.palladium.engine.dom.Node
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
 */
class PageLayout(private val page: Page, private val runOnScriptThread: (() -> Unit) -> Unit) : ScriptLayout {
    override var events: ScriptLayoutEvents? = null
    /** How many private layouts scripts have caused (a diagnostic: reads between mutations must not add to it). */
    @Volatile var layouts = 0; private set
    private var cache: RenderTree? = null
    private var cacheVersion = -1
    private var cacheKey = ""
    private val parsedStyles = HashMap<String, Stylesheet>()
    private val noImages = object : Resources { override fun image(url: String): ImageInfo? = page.images[url] as? ImageInfo }
    private val scrollPending = AtomicBoolean(); private val envPending = AtomicBoolean()

    override fun env(): Env = page.env()
    override val screenWidth get() = page.deviceWidth
    override val screenHeight get() = page.deviceHeight
    override val scrollX get() = page.scrollX
    override val scrollY get() = page.scrollY

    override fun tree(): RenderTree? = synchronized(page) {
        val doc = page.doc
        page.tree?.let { if (!page.dirty && page.layoutDocVersion == doc.version && it.doc === doc) return it }
        val env = page.env()
        val key = "${env.vw}x${env.vh}/${env.darkMode}/${env.resolution}/${env.deviceW}x${env.deviceH}"
        cache?.let { if (cacheVersion == doc.version && cacheKey == key && it.doc === doc) return it }
        val v = doc.version
        val t = try { Pipeline.layout(doc, page.layoutWidth, page.layoutHeight, page.platform.measurer, noImages, env, sheets(), useEmbedded = false) }
            catch (e: Exception) { page.platform.log("js: layout for script failed: $e"); return null }
        cache = t; cacheVersion = v; cacheKey = key; layouts++
        t
    }

    /** The document's stylesheets right now: `<style>` text (re-parsed only when it changed) and linked sheets the page has fetched. */
    private fun sheets(): List<Pair<Stylesheet, String>> {
        val out = ArrayList<Pair<Stylesheet, String>>()
        if (page.javascriptEnabled) out.add(parsedStyles.getOrPut("\u0000noscript") { CssParser.parse("noscript { display: none !important }") } to "")
        val root = page.doc.documentElement ?: return out
        for (e in sequenceOf(root) + root.descendants()) {
            if (e.isHtml("style")) out.add(parsedStyles.getOrPut(e.textContent) { CssParser.parse(e.textContent) } to (e.getAttribute("media") ?: ""))
            else if (e.isHtml("link")) {
                val rel = (e.getAttribute("rel") ?: "").lowercase().split(Regex("\\s+"))
                if ("stylesheet" !in rel || "alternate" in rel || e.hasAttribute("disabled")) continue
                val href = e.getAttribute("href") ?: continue
                page.cssCache[UrlUtil.resolve(page.doc.url, href.trim())]?.let { out.add(it to (e.getAttribute("media") ?: "")) }
            }
        }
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

    override fun invalidate() { page.onInvalidate?.invoke() }

    override fun hitTest(x: Double, y: Double): Node? {
        val t = tree() ?: return null
        val env = page.env()
        return page.hitTestTree(t, x, y, PaintOptions(page.scrollX, page.scrollY, env.vw, env.vh))
    }

    override fun post(task: () -> Unit) = runOnScriptThread(task)

    // Called from the host's threads. Several changes before the script thread gets to run collapse into one event
    // (about one per frame while scrolling, as in browsers).
    fun scrolled() { if (scrollPending.compareAndSet(false, true)) runOnScriptThread { scrollPending.set(false); events?.scrolled() } }
    fun environmentChanged() { if (envPending.compareAndSet(false, true)) runOnScriptThread { envPending.set(false); events?.environmentChanged() } }
}
