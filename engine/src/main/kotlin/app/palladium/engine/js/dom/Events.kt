package app.palladium.engine.js.dom

import app.palladium.engine.dom.Node
import app.palladium.engine.js.*
import java.util.IdentityHashMap

class EventObj(proto: JSObject?, val time: Double) : JSObject(proto) {
    var type = ""
    var bubbles = false
    var cancelable = false
    var target: Any? = JSNull
    var currentTarget: Any? = JSNull
    var phase = 0
    var defaultPrevented = false
    var stopped = false
    var stoppedNow = false
    var dispatching = false
    /** Arguments for the target's `on<type>` property instead of the event (window.onerror gets message, source, line, column, error). */
    var handlerArgs: Array<Any?>? = null
    override val className get() = "Event"
}

private class Listener(val type: String, val cb: Any?, val capture: Boolean, val once: Boolean) { var removed = false }

/** EventTarget machinery (listeners, capture/target/bubble dispatch) plus the Event constructors. */
class EventHub(private val r: Realm, private val wrap: (Node?) -> Any?) {
    private val listeners = IdentityHashMap<JSObject, ArrayList<Listener>>()
    private val protos = HashMap<String, JSObject>()

    fun create(type: String, bubbles: Boolean, cancelable: Boolean, kind: String = "Event"): EventObj =
        EventObj(protos[kind] ?: protos.getValue("Event"), r.nowMillis()).also { it.type = type; it.bubbles = bubbles; it.cancelable = cancelable }

    private fun pathOf(target: JSObject): List<JSObject> {
        if (target !is NodeObj) return listOf(target)
        val out = ArrayList<JSObject>()
        var n: Node? = target.node
        while (n != null) { (wrap(n) as? JSObject)?.let { out.add(it) }; n = n.parent }
        if (out.lastOrNull().let { it is NodeObj && it.node is app.palladium.engine.dom.Document }) out.add(r.global)
        return out
    }

    /** One listener: its error (or an engine fault) is reported and the other listeners still run. */
    private fun call(o: JSObject, cb: Any?, ev: EventObj, args: Array<Any?> = arrayOf(ev), handler: Boolean = false) {
        r.isolate {
            when {
                // an on<type> handler returning false cancels the event (onerror: returning true marks the error handled)
                JS.isCallable(cb) -> { val v = r.call(cb, o, args); if (handler && ev.cancelable && v == (args === ev.handlerArgs)) ev.defaultPrevented = true }
                cb is JSObject -> { val h = cb.get("handleEvent", cb); if (JS.isCallable(h)) r.call(h, cb, args) }
            }
        }
    }

    private fun invoke(o: JSObject, ev: EventObj, capture: Boolean?) {
        ev.currentTarget = o
        val ls = listeners[o]?.filter { it.type == ev.type && !it.removed && (capture == null || it.capture == capture) } ?: emptyList()
        for (l in ls) {
            if (l.removed) continue
            if (l.once) { l.removed = true; listeners[o]?.remove(l) }
            call(o, l.cb, ev)
            if (ev.stoppedNow) return
        }
        if (capture != true) { val h = o.get("on" + ev.type, o).let { if (JS.isCallable(it)) it else attributeHandler(o, ev.type) }; if (JS.isCallable(h)) call(o, h, ev, ev.handlerArgs ?: arrayOf(ev), handler = true) }
    }

    private val attrHandlers = java.util.WeakHashMap<app.palladium.engine.dom.Element, HashMap<String, Pair<String, Any?>>>()
    /** An `on<type>="..."` content attribute, compiled once per source text as `function (event) { ... }` with the element as `this`. */
    private fun attributeHandler(o: JSObject, type: String): Any? {
        val e = (o as? NodeObj)?.node as? app.palladium.engine.dom.Element ?: return null
        val src = e.getAttribute("on$type") ?: return null
        val cache = attrHandlers.getOrPut(e) { HashMap() }
        cache[type]?.let { if (it.first == src) return it.second }
        var fn: Any? = null
        r.isolate { fn = r.call(r.global.get("Function", r.global), Undefined, arrayOf("event", src)) }
        cache[type] = src to fn
        return fn
    }

    /** Dispatch [ev] at [target]; returns false if a listener called preventDefault on a cancelable event. */
    fun dispatch(target: JSObject, ev: EventObj): Boolean {
        if (ev.dispatching) throw r.makeException(r.errorProto, "InvalidStateError: event is already being dispatched")
        ev.dispatching = true; ev.stopped = false; ev.stoppedNow = false; ev.target = target
        try {
            val path = pathOf(target)
            for (i in path.size - 1 downTo 1) { if (ev.stopped) break; ev.phase = 1; invoke(path[i], ev, true) }
            if (!ev.stopped) { ev.phase = 2; invoke(path[0], ev, null) }
            if (ev.bubbles) for (i in 1 until path.size) { if (ev.stopped) break; ev.phase = 3; invoke(path[i], ev, false) }
        } finally { ev.phase = 0; ev.currentTarget = JSNull; ev.dispatching = false }
        return !ev.defaultPrevented
    }

    private fun targetOf(t: Any?): JSObject = t as? JSObject ?: r.global
    private fun optBool(o: Any?, k: String): Boolean = (o as? JSObject)?.let { JS.toBoolean(it.get(k, it)) } ?: false

    /** Define addEventListener/removeEventListener/dispatchEvent on [holder] (a prototype, or the global). */
    fun installTargetMethods(holder: JSObject) = with(r) {
        method(holder, "addEventListener", 2) { t, a, _ ->
            val cb = a.arg(1)
            if (cb is JSObject) {
                val o = targetOf(t); val type = JS.toStringSafe(a.arg(0))
                val capture = if (a.arg(2) is JSObject) optBool(a.arg(2), "capture") else JS.toBoolean(a.arg(2))
                val list = listeners.getOrPut(o) { ArrayList() }
                if (list.none { it.type == type && it.cb === cb && it.capture == capture }) list.add(Listener(type, cb, capture, optBool(a.arg(2), "once")))
            }
            Undefined
        }
        method(holder, "removeEventListener", 2) { t, a, _ ->
            val o = targetOf(t); val type = JS.toStringSafe(a.arg(0))
            val capture = if (a.arg(2) is JSObject) optBool(a.arg(2), "capture") else JS.toBoolean(a.arg(2))
            listeners[o]?.firstOrNull { it.type == type && it.cb === a.arg(1) && it.capture == capture }?.let { it.removed = true; listeners[o]?.remove(it) }
            Undefined
        }
        method(holder, "dispatchEvent", 1) { t, a, _ ->
            val ev = a.arg(0) as? EventObj ?: throw typeError("Failed to execute 'dispatchEvent': parameter 1 is not of type 'Event'.")
            dispatch(targetOf(t), ev)
        }
    }

    fun install() = with(r) {
        val base = JSObject(objectProto)
        protos["Event"] = base
        fun ev(t: Any?) = t as? EventObj ?: throw typeError("Illegal invocation")
        getter(base, "type") { t, _, _ -> ev(t).type }
        getter(base, "target") { t, _, _ -> ev(t).target }
        getter(base, "srcElement") { t, _, _ -> ev(t).target }
        getter(base, "currentTarget") { t, _, _ -> ev(t).currentTarget }
        getter(base, "bubbles") { t, _, _ -> ev(t).bubbles }
        getter(base, "cancelable") { t, _, _ -> ev(t).cancelable }
        getter(base, "defaultPrevented") { t, _, _ -> ev(t).defaultPrevented }
        getter(base, "eventPhase") { t, _, _ -> ev(t).phase.toDouble() }
        getter(base, "timeStamp") { t, _, _ -> ev(t).time }
        getter(base, "isTrusted") { _, _, _ -> false }
        method(base, "preventDefault", 0) { t, _, _ -> ev(t).let { if (it.cancelable) it.defaultPrevented = true }; Undefined }
        method(base, "stopPropagation", 0) { t, _, _ -> ev(t).stopped = true; Undefined }
        method(base, "stopImmediatePropagation", 0) { t, _, _ -> ev(t).let { it.stopped = true; it.stoppedNow = true }; Undefined }
        method(base, "composedPath", 0) { t, _, _ -> (ev(t).target as? JSObject)?.let { newArray(pathOf(it)) } ?: newArray() }

        fun define(name: String, parent: JSObject) {
            val proto = if (name == "Event") base else JSObject(parent)
            protos[name] = proto
            val c = ctor(name, 1, proto) { _, a, nt ->
                if (nt == null) throw typeError("Failed to construct '$name': Please use the 'new' operator")
                val e = EventObj(protoFromCtor(nt, proto), nowMillis()); e.type = JS.toStringSafe(a.arg(0))
                (a.arg(1) as? JSObject)?.let { init ->
                    e.bubbles = JS.toBoolean(init.get("bubbles", init)); e.cancelable = JS.toBoolean(init.get("cancelable", init))
                    for (k in init.ownKeys()) if (k is String && k != "bubbles" && k != "cancelable" && k != "composed" && init.getOwnProperty(k)?.enumerable == true) e.defineData(k, init.get(k, init), PWEC)
                }
                e
            }
            for ((k, v) in listOf("NONE" to 0.0, "CAPTURING_PHASE" to 1.0, "AT_TARGET" to 2.0, "BUBBLING_PHASE" to 3.0)) if (name == "Event") c.defineData(k, v, 0)
        }
        define("Event", base)
        for (n in listOf("CustomEvent", "UIEvent", "ErrorEvent", "PromiseRejectionEvent", "PopStateEvent", "HashChangeEvent")) define(n, base)
        for (n in listOf("MouseEvent", "KeyboardEvent", "FocusEvent", "InputEvent")) define(n, protos.getValue("UIEvent"))
        define("PointerEvent", protos.getValue("MouseEvent"))
        getter(protos.getValue("CustomEvent"), "detail") { t, _, _ -> (t as JSObject).getOwnProperty("detail")?.value ?: JSNull }
        installTargetMethods(global)
    }
}
