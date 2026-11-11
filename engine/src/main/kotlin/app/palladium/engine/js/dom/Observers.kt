package app.palladium.engine.js.dom

import app.palladium.engine.dom.Document
import app.palladium.engine.dom.Element
import app.palladium.engine.js.*
import app.palladium.engine.layout.Geometry
import app.palladium.engine.layout.InlineBox
import app.palladium.engine.layout.Rect
import java.util.concurrent.atomic.AtomicBoolean

/** One observed element of an IntersectionObserver; [index]/[intersecting] are the last reported state (index -1: nothing reported yet). */
internal class IoTarget(val el: Element) { var index = -1; var intersecting = false }
internal class RoTarget(val el: Element, val borderBox: Boolean) { var w = 0.0; var h = 0.0 }   // last reported size starts at 0x0, as in the spec

class IoObj(proto: JSObject?, val cb: Any?, val root: Element?, val rootMargin: String, val margin: DoubleArray, val marginPct: BooleanArray, val thresholds: DoubleArray) : JSObject(proto) {
    internal val targets = ArrayList<IoTarget>()
    override val className get() = "IntersectionObserver"
}
class RoObj(proto: JSObject?, val cb: Any?) : JSObject(proto) {
    internal val targets = ArrayList<RoTarget>()
    override val className get() = "ResizeObserver"
}

/**
 * IntersectionObserver and ResizeObserver over the forced-layout geometry. There is no frame loop: observers are re-checked when
 * they start observing, after the DOM changes (the check runs on the script thread once the current task is done), when the page
 * scrolls and when the viewport changes. A callback that itself changes the DOM triggers further checks, at most 20 in a row.
 */
class Observers(private val r: Realm, private val host: DomBindings.Host, private val doc: Document) {
    private val layout = host.layout
    private val rects get() = host.rects!!
    private val ios = ArrayList<IoObj>()
    private val ros = ArrayList<RoObj>()
    private val flushPending = AtomicBoolean()
    @Volatile private var inFlush = false
    @Volatile private var rerun = false
    private var chain = 0
    private var listening = false
    private val t0 = System.nanoTime()

    private fun watchDom() {
        if (listening) return
        listening = true
        doc.mutationListener = { mutated() }
        doc.attributeListener = { _, _ -> mutated() }
    }
    private fun mutated() { if (inFlush) rerun = true else requestFlush() }

    /** Re-check everything on the script thread after the current task (coalesced). */
    fun requestFlush() { if ((ios.isNotEmpty() || ros.isNotEmpty()) && flushPending.compareAndSet(false, true)) layout.post { flushPending.set(false); flush(true, true) } }

    fun flush(ro: Boolean, io: Boolean) {
        if (ios.isEmpty() && ros.isEmpty()) return
        inFlush = true
        try {
            if (ro) for (pass in 0 until 4) {            // a callback may resize things again: settle within a few passes
                val geo = host.geo.get() ?: break
                var fired = false
                for (o in ros.toList()) { val e = roEntries(o, geo); if (e.isNotEmpty()) { fired = true; deliver(o.cb, o, e) } }
                if (!fired) break
            }
            if (io) host.geo.get()?.let { geo -> for (o in ios.toList()) { val e = ioEntries(o, geo); if (e.isNotEmpty()) deliver(o.cb, o, e) } }
        } finally { inFlush = false }
        if (rerun) { rerun = false; if (chain++ < 20) requestFlush() } else chain = 0
    }

    private fun deliver(cb: Any?, self: JSObject, entries: List<Any?>) {
        try { r.call(cb, self, arrayOf(r.newArray(entries), self)) } catch (e: JSException) { r.reportError(e.value) }
    }

    // ---------------------------------------------------------------- IntersectionObserver
    private fun ioEntries(o: IoObj, geo: Geometry): List<Any?> {
        val sx = layout.scrollX; val sy = layout.scrollY
        val vw = geo.tree.layout.vw; val vh = geo.tree.layout.vh
        val rootRect = if (o.root == null) Rect(0.0, 0.0, vw, vh) else geo.paddingRect(o.root, sx, sy) ?: Rect.ZERO
        fun m(i: Int, base: Double) = if (o.marginPct[i]) o.margin[i] * base / 100 else o.margin[i]
        val bounds = Rect(rootRect.x - m(3, rootRect.w), rootRect.y - m(0, rootRect.h), rootRect.w + m(3, rootRect.w) + m(1, rootRect.w), rootRect.h + m(0, rootRect.h) + m(2, rootRect.h))
        val out = ArrayList<Any?>()
        for (t in o.targets) {
            val rendered = geo.isRendered(t.el)
            val tr = if (rendered) geo.boundingClientRect(t.el, sx, sy) else Rect.ZERO
            var inter: Rect? = if (rendered) tr else null
            // overflow containers between the target and the root clip it
            var p = t.el.parent
            while (inter != null && p is Element && p !== o.root) {
                if (geo.box(p)?.style?.clipsOverflow == true && p !== doc.documentElement && p !== doc.body) inter = geo.paddingRect(p, sx, sy)?.let { inter!!.intersect(it) }
                p = p.parent
            }
            inter = inter?.intersect(bounds)
            val area = tr.w * tr.h
            val ratio = if (inter == null) 0.0 else if (area > 0) (inter.w * inter.h / area).coerceIn(0.0, 1.0) else 1.0
            val isI = inter != null
            val idx = if (isI) o.thresholds.indexOfFirst { it > ratio }.let { if (it < 0) o.thresholds.size else it } else 0
            if (idx == t.index && isI == t.intersecting) continue
            t.index = idx; t.intersecting = isI
            val e = JSObject(r.objectProto)
            e.defineData("time", (System.nanoTime() - t0) / 1e6, PWEC)
            e.defineData("rootBounds", rects.make(bounds), PWEC)
            e.defineData("boundingClientRect", rects.make(tr), PWEC)
            e.defineData("intersectionRect", rects.make(inter ?: Rect.ZERO), PWEC)
            e.defineData("isIntersecting", isI, PWEC)
            e.defineData("intersectionRatio", ratio, PWEC)
            e.defineData("target", host.wrap(t.el), PWEC)
            out.add(e)
        }
        return out
    }

    // ---------------------------------------------------------------- ResizeObserver
    private fun roEntries(o: RoObj, geo: Geometry): List<Any?> {
        val dpr = layout.env().resolution
        val out = ArrayList<Any?>()
        for (t in o.targets) {
            val b = geo.box(t.el)
            val inline = b == null || b is InlineBox
            val w = if (inline) 0.0 else if (t.borderBox) b!!.w else b!!.contentW
            val h = if (inline) 0.0 else if (t.borderBox) b!!.h else b!!.contentH
            if (w == t.w && h == t.h) continue
            t.w = w; t.h = h
            val e = JSObject(r.objectProto)
            fun size(w: Double, h: Double) = r.newArray(listOf(JSObject(r.objectProto).also { it.defineData("inlineSize", w, PWEC); it.defineData("blockSize", h, PWEC) }))
            val cw = if (inline) 0.0 else b!!.contentW; val ch = if (inline) 0.0 else b!!.contentH
            e.defineData("target", host.wrap(t.el), PWEC)
            e.defineData("contentRect", rects.make(if (inline) 0.0 else b!!.pl, if (inline) 0.0 else b!!.pt, cw, ch), PWEC)
            e.defineData("borderBoxSize", size(if (inline) 0.0 else b!!.w, if (inline) 0.0 else b!!.h), PWEC)
            e.defineData("contentBoxSize", size(cw, ch), PWEC)
            e.defineData("devicePixelContentBoxSize", size(cw * dpr, ch * dpr), PWEC)
            out.add(e)
        }
        return out
    }

    // ---------------------------------------------------------------- constructors
    fun install() = with(r) {
        fun elArg(v: Any?): Element = (v as? NodeObj)?.node as? Element ?: throw typeError("parameter 1 is not of type 'Element'.")

        val ioProto = JSObject(objectProto)
        fun io(t: Any?) = t as? IoObj ?: throw typeError("Illegal invocation")
        ctor("IntersectionObserver", 1, ioProto) { _, a, nt ->
            if (nt == null) throw typeError("Constructor IntersectionObserver requires 'new'")
            if (!JS.isCallable(a.arg(0))) throw typeError("Failed to construct 'IntersectionObserver': The callback provided as parameter 1 is not a function.")
            val opts = a.arg(1) as? JSObject
            val root = opts?.get("root", opts)?.let { (it as? NodeObj)?.node as? Element }
            // rootMargin: 1-4 values in px or %, in CSS order top right bottom left
            val rmText = opts?.get("rootMargin", opts)?.let { if (it === Undefined) "0px" else JS.toStringSafe(it) } ?: "0px"
            val parts = rmText.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (parts.isEmpty() || parts.size > 4 || parts.any { !Regex("^-?[0-9.]+(px|%)$").matches(it) }) throw makeException(syntaxErrorProto, "Failed to construct 'IntersectionObserver': rootMargin must be specified in pixels or percent.")
            val four = when (parts.size) { 1 -> listOf(parts[0], parts[0], parts[0], parts[0]); 2 -> listOf(parts[0], parts[1], parts[0], parts[1]); 3 -> listOf(parts[0], parts[1], parts[2], parts[1]); else -> parts }
            val th = opts?.get("threshold", opts)
            val ths = when { th === Undefined || th == null -> listOf(0.0); th is JSArray -> (0 until th.length.toInt()).map { JS.toNumber(th.getIndex(it)) }; else -> listOf(JS.toNumber(th)) }
            if (ths.any { it.isNaN() || it < 0 || it > 1 }) throw makeException(rangeErrorProto, "Failed to construct 'IntersectionObserver': Threshold values must be numbers between 0 and 1.")
            val o = IoObj(protoFromCtor(nt, ioProto), a.arg(0), root, four.joinToString(" "), DoubleArray(4) { four[it].removeSuffix("px").removeSuffix("%").toDouble() }, BooleanArray(4) { four[it].endsWith("%") }, ths.sorted().toDoubleArray())
            o
        }
        method(ioProto, "observe", 1) { t, a, _ ->
            val o = io(t); val e = elArg(a.arg(0))
            if (o.targets.none { it.el === e }) { o.targets.add(IoTarget(e)); if (o !in ios) ios.add(o); watchDom(); requestFlush() }
            Undefined
        }
        method(ioProto, "unobserve", 1) { t, a, _ -> val o = io(t); val e = elArg(a.arg(0)); o.targets.removeAll { it.el === e }; if (o.targets.isEmpty()) ios.remove(o); Undefined }
        method(ioProto, "disconnect", 0) { t, _, _ -> io(t).let { it.targets.clear(); ios.remove(it) }; Undefined }
        method(ioProto, "takeRecords", 0) { _, _, _ -> newArray() }
        getter(ioProto, "root") { t, _, _ -> io(t).root?.let { host.wrap(it) } ?: JSNull }
        getter(ioProto, "rootMargin") { t, _, _ -> io(t).rootMargin }
        getter(ioProto, "thresholds") { t, _, _ -> newArray(io(t).thresholds.toList()) }

        val roProto = JSObject(objectProto)
        fun ro(t: Any?) = t as? RoObj ?: throw typeError("Illegal invocation")
        ctor("ResizeObserver", 1, roProto) { _, a, nt ->
            if (nt == null) throw typeError("Constructor ResizeObserver requires 'new'")
            if (!JS.isCallable(a.arg(0))) throw typeError("Failed to construct 'ResizeObserver': The callback provided as parameter 1 is not a function.")
            RoObj(protoFromCtor(nt, roProto), a.arg(0))
        }
        method(roProto, "observe", 1) { t, a, _ ->
            val o = ro(t); val e = elArg(a.arg(0))
            val box = (a.arg(1) as? JSObject)?.let { JS.toStringSafe(it.get("box", it)) } ?: "content-box"
            if (o.targets.none { it.el === e }) { o.targets.add(RoTarget(e, box == "border-box")); if (o !in ros) ros.add(o); watchDom(); requestFlush() }
            Undefined
        }
        method(roProto, "unobserve", 1) { t, a, _ -> val o = ro(t); val e = elArg(a.arg(0)); o.targets.removeAll { it.el === e }; if (o.targets.isEmpty()) ros.remove(o); Undefined }
        method(roProto, "disconnect", 0) { t, _, _ -> ro(t).let { it.targets.clear(); ros.remove(it) }; Undefined }
    }
}
