package app.palladium.engine.js.dom

import app.palladium.engine.dom.Element
import app.palladium.engine.js.*
import app.palladium.engine.layout.Geometry
import app.palladium.engine.layout.Rect
import app.palladium.engine.layout.RenderTree
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/** The [Geometry] of the layout scripts should see now; rebuilt only when [ScriptLayout.tree] hands out a new tree. */
class GeoCache(val layout: ScriptLayout) {
    private var tree: RenderTree? = null
    private var geo: Geometry? = null
    fun get(): Geometry? {
        val t = layout.tree() ?: return null
        if (t !== tree) { tree = t; geo = Geometry(t, t.layout.vw, t.layout.vh) }
        return geo
    }
}

class DomRectObj(proto: JSObject?, val x: Double, val y: Double, val w: Double, val h: Double) : JSObject(proto) {
    override val className get() = "DOMRect"
}

/** DOMRect / DOMRectReadOnly. */
class DomRects(r: Realm) {
    val proto = JSObject(r.objectProto)
    fun make(x: Double, y: Double, w: Double, h: Double): JSObject = DomRectObj(proto, x, y, w, h)
    fun make(rc: Rect) = make(rc.x, rc.y, rc.w, rc.h)
    init {
        with(r) {
            fun d(t: Any?) = t as? DomRectObj ?: throw typeError("Illegal invocation")
            getter(proto, "x") { t, _, _ -> d(t).x }
            getter(proto, "y") { t, _, _ -> d(t).y }
            getter(proto, "width") { t, _, _ -> d(t).w }
            getter(proto, "height") { t, _, _ -> d(t).h }
            getter(proto, "top") { t, _, _ -> d(t).let { min(it.y, it.y + it.h) } }
            getter(proto, "bottom") { t, _, _ -> d(t).let { max(it.y, it.y + it.h) } }
            getter(proto, "left") { t, _, _ -> d(t).let { min(it.x, it.x + it.w) } }
            getter(proto, "right") { t, _, _ -> d(t).let { max(it.x, it.x + it.w) } }
            method(proto, "toJSON", 0) { t, _, _ ->
                val o = JSObject(objectProto); val q = d(t)
                for ((k, v) in listOf("x" to q.x, "y" to q.y, "width" to q.w, "height" to q.h, "top" to min(q.y, q.y + q.h), "right" to max(q.x, q.x + q.w), "bottom" to max(q.y, q.y + q.h), "left" to min(q.x, q.x + q.w))) o.defineData(k, v, PWEC)
                o
            }
            fun num(a: Array<Any?>, i: Int) = if (a.arg(i) === Undefined) 0.0 else JS.toNumber(a.arg(i))
            val c = ctor("DOMRect", 0, proto) { _, a, nt -> DomRectObj(protoFromCtor(nt ?: throw typeError("Constructor DOMRect requires 'new'"), proto), num(a, 0), num(a, 1), num(a, 2), num(a, 3)) }
            global.defineData("DOMRectReadOnly", c, PWC)
            method(c, "fromRect", 0) { _, a, _ ->
                val o = a.arg(0) as? JSObject
                fun f(k: String) = o?.let { JS.toNumber(it.get(k, it)).let { v -> if (v.isNaN()) 0.0 else v } } ?: 0.0
                make(f("x"), f("y"), f("width"), f("height"))
            }
        }
    }
}

private fun px(v: Double) = Math.round(v).toDouble()

/** Layout geometry on elements and the document: boxes, offsets, client and scroll sizes, scrolling, hit testing. All read the forced-layout tree. */
object GeometryApis {
    fun install(r: Realm, elementProto: JSObject, host: DomBindings.Host, wrap: (Element) -> JSObject) = with(r) {
        val layout = host.layout
        val rects = DomRects(r).also { host.rects = it }
        fun el(t: Any?): Element = (t as? NodeObj)?.node as? Element ?: throw typeError("Illegal invocation")
        fun geo() = host.geo.get()
        /** Run [f] with the geometry, or return [none] when the page has no layout. */
        fun <T> g(none: T, f: (Geometry) -> T): T = geo()?.let(f) ?: none

        getter(elementProto, "offsetWidth") { t, _, _ -> val e = el(t); g(0.0) { px(it.offsetSize(e).first) } }
        getter(elementProto, "offsetHeight") { t, _, _ -> val e = el(t); g(0.0) { px(it.offsetSize(e).second) } }
        getter(elementProto, "offsetLeft") { t, _, _ -> val e = el(t); g(0.0) { px(it.offsetPos(e).first) } }
        getter(elementProto, "offsetTop") { t, _, _ -> val e = el(t); g(0.0) { px(it.offsetPos(e).second) } }
        getter(elementProto, "offsetParent") { t, _, _ -> val e = el(t); g<Any?>(JSNull) { gm -> gm.offsetParent(e)?.let { wrap(it) } ?: JSNull } }
        getter(elementProto, "clientLeft") { t, _, _ -> val e = el(t); g(0.0) { px(it.client(e)[0]) } }
        getter(elementProto, "clientTop") { t, _, _ -> val e = el(t); g(0.0) { px(it.client(e)[1]) } }
        getter(elementProto, "clientWidth") { t, _, _ -> val e = el(t); g(0.0) { px(it.client(e)[2]) } }
        getter(elementProto, "clientHeight") { t, _, _ -> val e = el(t); g(0.0) { px(it.client(e)[3]) } }
        getter(elementProto, "scrollWidth") { t, _, _ -> val e = el(t); g(0.0) { px(it.scrollSize(e).first) } }
        getter(elementProto, "scrollHeight") { t, _, _ -> val e = el(t); g(0.0) { px(it.scrollSize(e).second) } }

        // scroll offsets: the page scroller reads and moves the page; other elements keep their own offset (overflow containers)
        fun scrollOf(e: Element, vertical: Boolean): Double {
            val gm = geo()
            if (gm != null && gm.isScrollingElement(e) && gm.isRendered(e)) return if (vertical) layout.scrollY else layout.scrollX
            return if (vertical) e.scrollTop else e.scrollLeft
        }
        fun setScroll(e: Element, x: Double?, y: Double?) {
            val gm = geo() ?: return
            if (gm.isScrollingElement(e) && gm.isRendered(e)) { layout.scrollTo(x ?: layout.scrollX, y ?: layout.scrollY); return }
            val (mx, my) = gm.maxScroll(e)
            val nx = x?.coerceIn(0.0, mx) ?: e.scrollLeft; val ny = y?.coerceIn(0.0, my) ?: e.scrollTop
            if (nx != e.scrollLeft || ny != e.scrollTop) { e.scrollLeft = nx; e.scrollTop = ny; layout.invalidate(); layout.boxScrolled(e) }
        }
        fun num(v: Any?): Double? = if (v === Undefined) null else JS.toNumber(v).let { if (it.isNaN() || it.isInfinite()) 0.0 else it }
        accessor(elementProto, "scrollTop", { t, _, _ -> scrollOf(el(t), true) }) { t, a, _ -> setScroll(el(t), null, num(a.arg(0)) ?: 0.0); Undefined }
        accessor(elementProto, "scrollLeft", { t, _, _ -> scrollOf(el(t), false) }) { t, a, _ -> setScroll(el(t), num(a.arg(0)) ?: 0.0, null); Undefined }
        /** scrollTo(x, y) / scrollTo({left, top}) argument forms. */
        fun target(a: Array<Any?>): Pair<Double?, Double?> {
            val o = a.arg(0)
            return if (o is JSObject) num(o.get("left", o)) to num(o.get("top", o)) else num(o) to num(a.arg(1))
        }
        for (n in listOf("scrollTo", "scroll")) method(elementProto, n, 2) { t, a, _ -> val (x, y) = target(a); setScroll(el(t), x, y); Undefined }
        method(elementProto, "scrollBy", 2) { t, a, _ ->
            val e = el(t); val (dx, dy) = target(a)
            setScroll(e, dx?.let { scrollOf(e, false) + it }, dy?.let { scrollOf(e, true) + it }); Undefined
        }
        // scrollIntoView aligns the element in the page scroller (overflow containers in between are not scrolled)
        method(elementProto, "scrollIntoView", 1) { t, a, _ ->
            val e = el(t); val gm = geo() ?: return@method Undefined
            val rc = Rect.union(gm.layoutRects(e))
            if (!gm.isRendered(e)) return@method Undefined
            val opts = a.arg(0) as? JSObject
            fun opt(k: String, def: String) = opts?.get(k, opts)?.let { if (it === Undefined) def else JS.toStringSafe(it) } ?: def
            val block = if (opts != null) opt("block", "start") else if (a.arg(0) == false) "end" else "start"
            val inline = opt("inline", "nearest")
            val vw = gm.tree.layout.vw; val vh = gm.tree.layout.vh
            fun axis(pos: Double, size: Double, view: Double, cur: Double, mode: String): Double = when (mode) {
                "center" -> pos + size / 2 - view / 2
                "end" -> pos + size - view
                "nearest" -> if (pos < cur) pos else if (pos + size > cur + view) pos + size - view else cur
                else -> pos
            }
            layout.scrollTo(axis(rc.x, rc.w, vw, layout.scrollX, inline), axis(rc.y, rc.h, vh, layout.scrollY, block))
            Undefined
        }

        method(elementProto, "getBoundingClientRect", 0) { t, _, _ ->
            val e = el(t)
            rects.make(g(Rect.ZERO) { it.boundingClientRect(e, layout.scrollX, layout.scrollY) })
        }
        method(elementProto, "getClientRects", 0) { t, _, _ ->
            val e = el(t)
            newArray(g(emptyList<Rect>()) { it.clientRects(e, layout.scrollX, layout.scrollY) }.map { rects.make(it) })
        }
    }

    /** document.elementFromPoint & co, and the page scroller. */
    fun installDocument(r: Realm, docProto: JSObject, host: DomBindings.Host, wrap: (Element?) -> Any?) = with(r) {
        val layout = host.layout
        fun at(a: Array<Any?>): Element? {
            val x = JS.toNumber(a.arg(0)); val y = JS.toNumber(a.arg(1))
            if (x.isNaN() || y.isNaN()) throw typeError("Failed to execute 'elementFromPoint': The provided double value is non-finite.")
            val env = layout.env()
            if (x < 0 || y < 0 || x > env.vw || y > env.vh) return null
            var n = layout.hitTest(x, y)
            while (n != null && n !is Element) n = n.parent
            return n as? Element
        }
        method(docProto, "elementFromPoint", 2) { _, a, _ -> wrap(at(a)) ?: JSNull }
        // the hit element and its ancestors (not every box under the point)
        method(docProto, "elementsFromPoint", 2) { _, a, _ ->
            val out = ArrayList<Any?>(); var e: app.palladium.engine.dom.Node? = at(a)
            while (e is Element) { out.add(wrap(e)); e = e.parent }
            newArray(out)
        }
    }
}
