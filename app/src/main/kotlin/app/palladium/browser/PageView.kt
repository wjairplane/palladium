package app.palladium.browser

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.OverScroller
import app.palladium.engine.browser.Tab
import app.palladium.engine.dom.Document
import app.palladium.engine.dom.Element
import app.palladium.engine.dom.Node
import app.palladium.engine.layout.BlockBox
import app.palladium.engine.layout.RenderTree
import app.palladium.engine.layout.ReplacedBox
import app.palladium.engine.paint.ContentCountingGfx
import app.palladium.engine.paint.Highlight
import app.palladium.engine.paint.PaintOptions
import app.palladium.engine.selftest.TapTarget
import app.palladium.engine.selftest.findMediaPlayTarget
import app.palladium.engine.selftest.findTapTarget
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

/** Renders a Tab's page and handles scrolling, zooming and taps. Coordinates: CSS px of the layout viewport. */
class PageView(context: Context, private val measurer: AndroidMeasurer) : View(context) {
    var tab: Tab? = null
        set(v) {
            field = v
            scrollXc = 0.0; scrollYc = 0.0; userZoom = 1.0; tree = null; scriptScroll = null; nextLayoutAt = 0L
            clearScrollTargets()
            requestLayoutAsync(); invalidate()
        }
    var scrollXc = 0.0; var scrollYc = 0.0
    /** true while a native text editor is shown over the focused control */
    var hideFocusedControl = false
    var userZoom = 1.0
    var highlights: List<Highlight> = emptyList()
    var onLongPressNode: ((Node?, Float, Float) -> Unit)? = null
    var onScrollChanged: ((Double) -> Unit)? = null
    /** called after every draw so overlays (the text editor) can follow the page when scroll or layout changes without a scroll event */
    var onPainted: (() -> Unit)? = null
    var caretOn = true

    private val density = resources.displayMetrics.density.toDouble()
    private val scroller = OverScroller(context)
    private val main = Handler(Looper.getMainLooper())
    private val layoutExec = Executors.newSingleThreadExecutor { r -> app.palladium.engine.page.Memory.guard(Thread(r, "palladium-layout")).also { it.isDaemon = true; it.priority = Thread.NORM_PRIORITY - 1; app.palladium.engine.page.Profiler.watch(it) } }
    private var tree: RenderTree? = null
    /** A layout is queued or running on [layoutExec]: never more than one. */
    private var layoutPending = false
    /** Uptime before which no new layout starts: a page whose scripts change it every frame is laid out at most half the time. */
    private var nextLayoutAt = 0L
    private var layoutDelayed = false
    /** Where a page script last scrolled to, while our layout is too short to get there (the script measured a newer one). */
    private var scriptScroll: DoubleArray? = null

    /** Scale from CSS px to device px. */
    val scale: Double get() = density * (tab?.page?.initialScale ?: 1.0) * userZoom
    val viewportWc get() = width / scale
    val viewportHc get() = height / scale

    init {
        isFocusable = true; isFocusableInTouchMode = true
        setBackgroundColor(Color.WHITE)
        setWillNotDraw(false)
    }

    fun deviceCssWidth() = width / density
    fun deviceCssHeight() = height / density

    /**
     * Lay the page out on [layoutExec] if it changed. UI thread only; never waits: the layout (which may wait for a page script to
     * finish) runs on its own thread, one at a time, and a request made meanwhile is answered when it ends.
     */
    fun requestLayoutAsync() {
        val t = tab ?: return
        val page = t.page
        resetZoomForNewDoc(page.doc)
        if (tree?.doc !== page.doc) tree = null
        if (layoutPending) return
        if (!page.dirty && page.tree != null) { tree = page.tree; return }
        val wait = nextLayoutAt - SystemClock.uptimeMillis()
        if (wait > 0) {
            if (!layoutDelayed) { layoutDelayed = true; main.postDelayed({ layoutDelayed = false; requestLayoutAsync() }, wait) }
            return
        }
        layoutPending = true
        layoutExec.submit {
            val start = SystemClock.uptimeMillis()
            try { page.ensureLayout() } catch (e: Throwable) { android.util.Log.e("Palladium", "layout", e); logFailure("layout failed", e) }
            val end = SystemClock.uptimeMillis()
            main.post {
                layoutPending = false
                if (tab?.page !== page) { requestLayoutAsync(); invalidate(); return@post }
                // The loader may have published a newer tree since the layout thread finished.
                page.tree?.takeIf { it.doc === page.doc }?.let { tree = it }
                nextLayoutAt = end + minOf(end - start, 1000L)
                scriptScroll?.let { s -> scrollXc = s[0]; scrollYc = s[1]; if (!page.dirty) scriptScroll = null; clampScroll(); onScrollChanged?.invoke(scrollYc) }
                clampScroll(); invalidate(); if (page.dirty) requestLayoutAsync()
            }
        }
    }

    fun contentHeight() = tab?.page?.contentHeight ?: 0.0
    fun contentWidth() = max(tab?.page?.contentWidth ?: 0.0, tab?.page?.layoutWidth ?: 0.0)

    fun clampScroll() {
        val maxY = max(0.0, contentHeight() - viewportHc)
        val maxX = max(0.0, contentWidth() - viewportWc)
        scrollYc = scrollYc.coerceIn(0.0, maxY); scrollXc = scrollXc.coerceIn(0.0, maxX)
        tab?.lastScrollX = scrollXc
        tab?.lastScrollY = scrollYc
    }

    fun scrollToY(y: Double) { scroller.forceFinished(true); scrollYc = y; clampScroll(); onScrollChanged?.invoke(scrollYc); invalidate() }
    /** A page script scrolled (window.scrollTo): move both axes. */
    fun scrollTo(x: Double, y: Double) {
        scroller.forceFinished(true); scrollXc = x; scrollYc = y; clampScroll()
        scriptScroll = if (scrollXc < x - 0.5 || scrollYc < y - 0.5) doubleArrayOf(x, y) else null   // aim again after the next layout
        onScrollChanged?.invoke(scrollYc); invalidate()
    }

    /** A new document starts at its own scale: the zoom of the page before it does not carry over (it did, across link taps). */
    private fun resetZoomForNewDoc(doc: Document? = tab?.page?.doc) {
        val d = doc ?: return
        if (zoomDoc?.get() === d) return
        zoomDoc = WeakReference(d)
        clearScrollTargets()
        if (userZoom != 1.0) { userZoom = 1.0; scrollXc = 0.0 }
    }
    private var zoomDoc: WeakReference<Document>? = null

    private fun opts() = PaintOptions(scrollXc, scrollYc, viewportWc, viewportHc, tab?.focused, caretOn, highlights, false, hideFocusedControl)

    override fun onDraw(canvas: Canvas) {
        val t = tab ?: return
        val page = t.page
        resetZoomForNewDoc(page.doc)
        if (page.dirty || tree == null || tree?.doc !== page.doc) requestLayoutAsync()
        val tr = tree?.takeIf { it.doc === page.doc } ?: page.tree ?: return
        canvas.save()
        val s = scale.toFloat()
        canvas.scale(s, s)
        val p0 = SystemClock.uptimeMillis()
        val g = ContentCountingGfx(AndroidGfx(canvas, measurer))
        try { page.paintTree(tr, g, opts()) } catch (e: Throwable) { android.util.Log.e("Palladium", "paint", e); logFailure("paint failed", e) }
        val paintMs = SystemClock.uptimeMillis() - p0
        // first contentful paint: the first frame of this page that drew text or an image, timed from the start of its load
        if (g.content > 0 && contentDoc?.get() !== tr.doc && tr.doc === page.doc) {
            contentDoc = WeakReference(tr.doc)
            val st = page.timing.startNanos
            if (st != 0L) { val ms = (System.nanoTime() - st) / 1_000_000; page.timing.firstContentMs = ms; log?.invoke("paint: first content at $ms ms after the load started (frame $paintMs ms, page ${contentHeight().toInt()} px tall)") }
        }
        // diagnostics: the first frame of each laid-out page and the slow ones (a few per page)
        if (lastPaintedDoc?.get() !== tr.doc) {
            lastPaintedDoc = WeakReference(tr.doc)
            slowFrames = 0
            if (tr.doc === page.doc && page.timing.startNanos != 0L) log?.invoke("paint: first frame $paintMs ms (page ${contentHeight().toInt()} px tall)")
        }
        if (paintMs >= SLOW_FRAME_MS && slowFrames++ < 5) log?.invoke("paint: slow frame $paintMs ms at y=${scrollYc.toInt()}")
        canvas.restore()
        onPainted?.invoke()
        // scroll indicator
        val ch = contentHeight()
        if (ch > viewportHc + 1) {
            val vh = height.toFloat()
            val th = max(24f * density.toFloat(), (vh * viewportHc / ch).toFloat())
            val ty = ((vh - th) * (scrollYc / (ch - viewportHc))).toFloat()
            indicator.color = 0x55000000
            canvas.drawRoundRect(width - 4f * density.toFloat(), ty, width - 1f * density.toFloat(), ty + th, 2f, 2f, indicator)
        }
    }
    private val indicator = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    /** Diagnostics log (the app's), for paint times. */
    var log: ((String) -> Unit)? = null
    private var lastPaintedDoc: WeakReference<Document>? = null
    private var contentDoc: WeakReference<Document>? = null
    private var slowFrames = 0
    private companion object {
        const val SLOW_FRAME_MS = 100L
        /** Stacks already logged this run: a failure that repeats on every frame or tap is logged once. */
        val seenStacks: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())
    }

    /** Log a caught exception with its top 6 frames, once per distinct stack per run (the log line otherwise has no stack). Any thread. */
    private fun logFailure(what: String, ex: Throwable) {
        val frames = ex.stackTrace.take(6).joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}(${it.fileName}:${it.lineNumber})" }
        if (!seenStacks.add(ex.javaClass.name + " " + frames)) return
        log?.invoke("$what: $ex at $frames")
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            scrollXc = scroller.currX / scale; scrollYc = scroller.currY / scale
            clampScroll(); onScrollChanged?.invoke(scrollYc)
            postInvalidateOnAnimation()
        }
    }

    // ------------------------------------------------------------------ gestures
    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean { scroller.forceFinished(true); scriptScroll = null; downX = e.x; downY = e.y; downTime = e.eventTime; scrolled = false; clearScrollTargets(); return true }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            resetZoomForNewDoc()
            scrolled = true
            if (scrollFrames(e1?.x ?: downX, e1?.y ?: downY, dx / scale, dy / scale) || scrollInnerContainer(e1?.x ?: downX, e1?.y ?: downY, dx / scale, dy / scale)) { invalidate(); return true }
            scrollXc += dx / scale; scrollYc += dy / scale
            clampScroll(); onScrollChanged?.invoke(scrollYc); invalidate(); return true
        }
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            val maxY = (max(0.0, contentHeight() - viewportHc) * scale).toInt()
            val maxX = (max(0.0, contentWidth() - viewportWc) * scale).toInt()
            scroller.fling((scrollXc * scale).toInt(), (scrollYc * scale).toInt(), -vx.toInt(), -vy.toInt(), 0, maxX, 0, maxY)
            postInvalidateOnAnimation(); return true
        }
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            val t = tab ?: return false
            try {
                val node = hit(e.x, e.y, "single tap")
                // page scripts first, then the default action: later, posted back to this thread (never waits here). The tab logs the `tap:` line.
                t.click(node, tapAt(e) + (if (hitNote.isEmpty()) "" else " [$hitNote]"))
            } catch (ex: Throwable) { android.util.Log.e("Palladium", "tap", ex); logFailure("tap: ${tapAt(e)} failed", ex) }
            invalidate(); return true
        }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            log?.invoke("tap: ${tapAt(e)} → double tap, zoom")
            val target = if (userZoom > 1.05) 1.0 else 2.0
            zoomAround(e.x, e.y, target / userZoom); return true
        }
        override fun onLongPress(e: MotionEvent) { log?.invoke("tap: ${tapAt(e)} → long press"); onLongPressNode?.invoke(hit(e.x, e.y, "long press"), e.x, e.y) }
    })

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean { zoomAround(d.focusX, d.focusY, d.scaleFactor.toDouble()); return true }
        /** A pinch that ends within 7% of the page's own size lands on it exactly (101% made the page a little wider than the screen and its text soft). */
        override fun onScaleEnd(d: ScaleGestureDetector) { if (userZoom != 1.0 && userZoom in 0.93..1.07) zoomAround(d.focusX, d.focusY, 1.0 / userZoom) }
    })

    fun zoomAround(fx: Float, fy: Float, factor: Double) {
        val before = scale
        val cx = scrollXc + fx / before; val cy = scrollYc + fy / before
        userZoom = (userZoom * factor).coerceIn(0.5, 6.0)
        val after = scale
        scrollXc = cx - fx / after; scrollYc = cy - fy / after
        clampScroll(); invalidate()
    }

    /** Where the finger is, for the `tap:` log lines: device px, scroll (CSS px) and the page's scale. */
    private fun tapAt(e: MotionEvent): String {
        val pg = tab?.page
        // the scale is the page's own (its viewport meta against the screen's width) times the user's zoom: both shown, so a 101% says which one it is
        val parts = if (pg == null) "" else " (page ${"%.3f".format(pg.initialScale)}: layout ${pg.layoutWidth.toInt()} of ${pg.deviceWidth.toInt()} px, zoom ${"%.3f".format(userZoom)})"
        return "(${e.x.toInt()},${e.y.toInt()}) y=${scrollYc.toInt()} scale=${(scale * 100 / density).toInt()}%$parts"
    }
    private var downX = 0f; private var downY = 0f; private var downTime = 0L; private var scrolled = false
    /** Why the last [hit] found nothing, for the `tap:` line ("" if it found something or was never called). */
    private var hitNote = ""

    /** The node under a point, on the layout the user sees (the one onDraw paints). */
    fun hit(x: Float, y: Float, by: String = "tap"): Node? {
        hitNote = ""
        resetZoomForNewDoc()
        val t = tab
        if (t == null) { hitNote = "no tab"; return null }
        val tr = tree?.takeIf { it.doc === t.page.doc } ?: t.page.tree
        if (tr == null) { hitNote = "no layout yet"; return null }
        return try { t.page.hitTestTree(tr, x / scale, y / scale, opts()) } catch (e: Throwable) { hitNote = "hit test failed: $e"; logFailure("tap: hit test failed ($by)", e); null }
    }

    /** The overflow:auto/scroll elements under the finger when the gesture's first scroll event came, innermost first; null until then. One hit test per gesture, not one per event. */
    private var scrollTargets: List<Element>? = null

    /** The iframes under the finger when the gesture's first scroll event came, innermost first (a frame scrolls its own document before the page around it does). */
    private var frameTargets: List<app.palladium.engine.page.FrameContext>? = null

    private fun clearScrollTargets() { scrollTargets = null; frameTargets = null }

    /** A drag that starts inside an iframe scrolls that frame's document while it can; true if it moved. */
    private fun scrollFrames(x: Float, y: Float, dx: Double, dy: Double): Boolean {
        val t = tab ?: return false
        val targets = frameTargets ?: run {
            val found = ArrayList<app.palladium.engine.page.FrameContext>()
            val top = t.page
            var p = top.ownerOf(hit(x, y, "frame scroll"))
            while (p != null && p !== top) { p.frameContext?.let { found.add(it) }; p = p.parentPage }
            found.also { frameTargets = it }
        }
        for (c in targets) if (c.scrollBy(dx, dy)) return true
        return false
    }

    private fun isScroller(tr: RenderTree, n: Element): Boolean {
        val st = (tr.boxes[n] as? BlockBox)?.style ?: return false
        return (st.overflowY == "auto" || st.overflowY == "scroll" || st.overflowX == "auto" || st.overflowX == "scroll") && n !== tr.doc.documentElement && n !== tr.doc.body
    }

    /** Scroll an overflow:auto/scroll element under the finger first; returns true if it consumed the delta. */
    private fun scrollInnerContainer(x: Float, y: Float, dx: Double, dy: Double): Boolean {
        val tr = tree ?: return false
        val targets = scrollTargets ?: run {
            val found = ArrayList<Element>()
            var n: Node? = hit(x, y, "inner scroll")
            while (n != null) { if (n is Element && isScroller(tr, n)) found.add(n); n = n.parent }
            found.also { scrollTargets = it }
        }
        for (n in targets) {
            val box = tr.boxes[n] as? BlockBox ?: continue
            val maxY = max(0.0, box.scrollH - (box.h - box.bt - box.bb)); val maxX = max(0.0, box.scrollW - (box.w - box.bl - box.br))
            val ny = (n.scrollTop + dy).coerceIn(0.0, maxY); val nx = (n.scrollLeft + dx).coerceIn(0.0, maxX)
            if (ny != n.scrollTop || nx != n.scrollLeft) { n.scrollTop = ny; n.scrollLeft = nx; tab?.page?.boxScrolled(n); return true }
        }
        return false
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        if (!scaleDetector.isInProgress) gestures.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) clearScrollTargets()
        // a quick touch that moved a little but became a scroll: the one way a tap is lost to the gesture detector
        if (event.actionMasked == MotionEvent.ACTION_UP && scrolled && event.eventTime - downTime < 400 && Math.hypot((event.x - downX).toDouble(), (event.y - downY).toDouble()) < 48 * density) {
            log?.invoke("tap: ${tapAt(event)} → read as a scroll (moved ${Math.hypot((event.x - downX).toDouble(), (event.y - downY).toDouble()).toInt()} px in ${event.eventTime - downTime} ms)")
        }
        return true
    }

    fun selfTestTarget(e: Element, fx: Double, fy: Double): TapTarget? {
        resetZoomForNewDoc()
        val page = tab?.page ?: return null
        val tr = tree?.takeIf { it.doc === page.doc } ?: page.tree ?: return null
        val initial = screenRectOf(e)?.let { r -> (r[0] + r[2] * fx) / scale to (r[1] + r[3] * fy) / scale }
        val options = opts()
        return findTapTarget(e, tr, options, fx, fy, initial) { x, y -> page.hitTestTree(tr, x, y, options) }
    }

    fun selfTestMediaPlayTarget(e: Element): TapTarget? {
        resetZoomForNewDoc()
        val page = tab?.page ?: return null
        val tr = tree?.takeIf { it.doc === page.doc } ?: page.tree ?: return null
        val owner = page.ownerOf(e) ?: return null
        val ownerTree = if (owner === page) tr else owner.tree ?: return null
        val box = ownerTree.boxes[e] as? ReplacedBox ?: return null
        val (boxX, boxY) = if (owner === page) tr.layout.docPos(box)
        else page.absoluteRect(e)?.let { it[0] to it[1] } ?: return null
        val options = opts()
        return findMediaPlayTarget(box, boxX - scrollXc, boxY - scrollYc, options) { x, y ->
            owner.lastControlHit = null
            if (page.hitTestTree(tr, x, y, options) === e) owner.lastControlHit else null
        }.also { if (it == null) owner.lastControlHit = null }
    }

    /** Screen rect (px) of an element's border box, or null. */
    fun screenRectOf(e: Element): FloatArray? {
        val r = tab?.page?.absoluteRect(e) ?: return null   // also for an element of an iframe's document
        val s = scale
        return floatArrayOf(((r[0] - scrollXc) * s).toFloat(), ((r[1] - scrollYc) * s).toFloat(), (r[2] * s).toFloat(), (r[3] * s).toFloat())
    }

    fun ensureVisible(e: Element) {
        val r = tab?.page?.absoluteRect(e) ?: return
        val y = r[1]
        if (y < scrollYc || y + r[3] > scrollYc + viewportHc * 0.6) scrollToY(y - viewportHc * 0.3)
    }

    fun docPosOf(e: Element): Double? = tab?.page?.absoluteRect(e)?.get(1)
}
