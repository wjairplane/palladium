package app.palladium.engine.js.dom

import app.palladium.engine.css.MediaEval
import app.palladium.engine.css.MediaQueries
import app.palladium.engine.dom.Document
import app.palladium.engine.dom.Element
import app.palladium.engine.js.*

class MqlObj(proto: JSObject?, val query: String, val media: String) : JSObject(proto) {
    var last = false
    override val className get() = "MediaQueryList"
}

/**
 * The window's view of the page: viewport and screen metrics, scroll position and scrolling, `matchMedia`, and the observers.
 * Everything reads the page's own environment ([ScriptLayout.env]), the same one `@media` rules are evaluated against.
 */
object WindowApis {
    fun install(r: Realm, doc: Document, host: DomBindings.Host) = with(r) {
        val layout = host.layout
        val g = global
        fun env() = layout.env()
        /** A window property that reads live; assigning replaces it with a plain value, as these are [Replaceable] on the web. */
        fun live(name: String, f: () -> Any?) = g.defineAccessor(name, native("get $name", 0) { _, _, _ -> f() }, native("set $name", 1) { _, a, _ -> g.defineData(name, a.arg(0), PWEC); Undefined }, PC or PE)
        // whole numbers, as in Chrome (long attributes): a phone's width in CSS px is fractional (1080 px at density 2.75 is 392.727...), and YouTube sends
        // innerWidth/screen.width as `screen_width_points` and `window_width_points`, int32 fields its server answers 400 "Invalid value" for when fractional
        fun whole(v: Double) = Math.round(v).toDouble()
        live("innerWidth") { whole(env().vw) }; live("innerHeight") { whole(env().vh) }
        live("outerWidth") { whole(env().vw) }; live("outerHeight") { whole(env().vh) }
        live("devicePixelRatio") { env().resolution }
        live("scrollX") { layout.scrollX }; live("pageXOffset") { layout.scrollX }
        live("scrollY") { layout.scrollY }; live("pageYOffset") { layout.scrollY }
        for (n in listOf("screenX", "screenY", "screenLeft", "screenTop")) g.defineData(n, 0.0, PWEC)
        // the window is a top-level browsing context without frames (iframes are not rendered): its own parent and top, `frames` is the window,
        // no child frames (so `window.frames['name']` and `window[0]` are undefined, as for a page with no iframe), no opener, not closed
        for (n in listOf("parent", "top", "frames")) g.defineData(n, g, PWC)
        for (n in listOf("opener", "frameElement")) g.defineData(n, JSNull, PWC)
        g.defineData("closed", false, PWC)
        g.defineData("name", "", PWEC)
        live("length") { 0.0 }
        live("origin") { try { java.net.URI(doc.url).let { u -> if (u.host != null) "${u.scheme}://${u.rawAuthority}" else "null" } } catch (e: Exception) { "null" } }
        live("isSecureContext") { try { java.net.URI(doc.url).let { u -> u.scheme == "https" || u.host == "localhost" || u.host == "127.0.0.1" } } catch (e: Exception) { false } }

        fun num(v: Any?): Double? = if (v === Undefined) null else JS.toNumber(v).let { if (it.isNaN() || it.isInfinite()) 0.0 else it }
        fun target(a: Array<Any?>): Pair<Double?, Double?> { val o = a.arg(0); return if (o is JSObject) num(o.get("left", o)) to num(o.get("top", o)) else num(o) to num(a.arg(1)) }
        for (n in listOf("scrollTo", "scroll")) method(g, n, 2) { _, a, _ -> val (x, y) = target(a); layout.scrollTo(x ?: layout.scrollX, y ?: layout.scrollY); Undefined }
        method(g, "scrollBy", 2) { _, a, _ -> val (dx, dy) = target(a); layout.scrollTo(layout.scrollX + (dx ?: 0.0), layout.scrollY + (dy ?: 0.0)); Undefined }
        for (n in listOf("focus", "blur", "alert", "print")) method(g, n, 0) { _, _, _ -> Undefined }

        // ---- screen (CSS px) and the visual viewport (no pinch zoom is tracked: it is the layout viewport)
        val screen = JSObject(objectProto)
        getter(screen, "width") { _, _, _ -> whole(layout.screenWidth) }; getter(screen, "height") { _, _, _ -> whole(layout.screenHeight) }
        getter(screen, "availWidth") { _, _, _ -> whole(layout.screenWidth) }; getter(screen, "availHeight") { _, _, _ -> whole(layout.screenHeight) }
        getter(screen, "availLeft") { _, _, _ -> 0.0 }; getter(screen, "availTop") { _, _, _ -> 0.0 }
        getter(screen, "colorDepth") { _, _, _ -> 24.0 }; getter(screen, "pixelDepth") { _, _, _ -> 24.0 }
        val orientation = JSObject(objectProto)
        getter(orientation, "type") { _, _, _ -> if (env().vw > env().vh) "landscape-primary" else "portrait-primary" }
        getter(orientation, "angle") { _, _, _ -> 0.0 }
        host.hub.installTargetMethods(orientation)
        screen.defineData("orientation", orientation, PWEC)
        g.defineData("screen", screen, PWC)
        val vv = JSObject(objectProto)
        getter(vv, "width") { _, _, _ -> env().vw }; getter(vv, "height") { _, _, _ -> env().vh }
        getter(vv, "offsetLeft") { _, _, _ -> 0.0 }; getter(vv, "offsetTop") { _, _, _ -> 0.0 }
        getter(vv, "pageLeft") { _, _, _ -> layout.scrollX }; getter(vv, "pageTop") { _, _, _ -> layout.scrollY }
        getter(vv, "scale") { _, _, _ -> 1.0 }
        host.hub.installTargetMethods(vv)
        g.defineData("visualViewport", vv, PWC)

        // ---- matchMedia: the same evaluator as @media rules, against the page's environment
        val mqls = ArrayList<MqlObj>()
        val mqlProto = JSObject(objectProto)
        host.hub.installTargetMethods(mqlProto)            // addEventListener / removeEventListener / dispatchEvent
        fun mql(t: Any?) = t as? MqlObj ?: throw typeError("Illegal invocation")
        fun evalQuery(q: String) = MediaEval.matches(q, env())
        getter(mqlProto, "matches") { t, _, _ -> evalQuery(mql(t).query) }
        getter(mqlProto, "media") { t, _, _ -> mql(t).media }
        mqlProto.defineData("onchange", JSNull, PWEC)
        for ((legacy, modern) in listOf("addListener" to "addEventListener", "removeListener" to "removeEventListener")) method(mqlProto, legacy, 1) { t, a, _ ->
            call(mqlProto.get(modern, mqlProto), t, arrayOf("change", a.arg(0))); Undefined
        }
        ctor("MediaQueryList", 0, mqlProto) { _, _, _ -> throw typeError("Illegal constructor") }
        method(g, "matchMedia", 1) { _, a, _ ->
            if (a.isEmpty()) throw typeError("Failed to execute 'matchMedia' on 'Window': 1 argument required, but only 0 present.")
            val q = JS.toStringSafe(a.arg(0))
            val m = MqlObj(mqlProto, q, MediaQueries.serialize(q)).also { it.last = evalQuery(q) }
            mqls.add(m); if (mqls.size > 500) mqls.removeAt(0)   // every list stays live so `change` reaches its listeners
            m
        }

        // ---- observers and delivery of scroll / resize / media change from the page
        val observers = Observers(r, host, doc)
        observers.install()
        var lastW = env().vw; var lastH = env().vh
        fun fire(type: String, target: JSObject, bubbles: Boolean, init: (EventObj) -> Unit = {}) {
            isolate { host.hub.dispatch(target, host.hub.create(type, bubbles, false).also(init)) }
            runMicrotasks()
        }
        layout.events = object : ScriptLayoutEvents {
            override fun scrolled() {
                (host.wrap(doc) as? JSObject)?.let { fire("scroll", it, true) }
                observers.flush(ro = false, io = true)
            }
            override fun environmentChanged() {
                val e = env()
                if (e.vw != lastW || e.vh != lastH) { lastW = e.vw; lastH = e.vh; fire("resize", g, false) }
                for (m in mqls.toList()) {
                    val now = evalQuery(m.query)
                    if (now != m.last) {
                        m.last = now
                        fire("change", m, false) { ev -> ev.defineData("media", m.media, PWEC); ev.defineData("matches", now, PWEC) }
                    }
                }
                observers.flush(ro = true, io = true)
            }
            override fun boxesScrolled(boxes: List<Element>) {
                for (b in boxes) (host.wrap(b) as? JSObject)?.let { fire("scroll", it, false) }
                observers.flush(ro = false, io = true)
            }
        }
    }
}
