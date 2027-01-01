package app.palladium.engine.js.dom

import app.palladium.engine.dom.Element
import app.palladium.engine.dom.Node
import app.palladium.engine.dom.ShadowRoot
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
    /** The `composed` flag: the event also crosses shadow roots on its way up. */
    var composed = false
    /** `isTrusted`: made by the browser for something the user did (a key, typing, a tap), not by a script. */
    var trusted = false
    /** `relatedTarget` of mouse and focus events (retargeted for each listener that sits outside a shadow tree it comes from). */
    var relatedTarget: Any? = JSNull
    /** The event path while dispatching (for `composedPath()`). */
    internal var path: List<EventHub.PathItem> = emptyList()
    /** Arguments for the target's `on<type>` property instead of the event (window.onerror gets message, source, line, column, error). */
    var handlerArgs: Array<Any?>? = null
    override val className get() = "Event"
}

private class Listener(val type: String, val cb: Any?, val capture: Boolean, val once: Boolean) { var removed = false }

/** EventTarget machinery (listeners, capture/target/bubble dispatch) plus the Event constructors. */
class EventHub(private val r: Realm, private val wrap: (Node?) -> Any?) {
    /**
     * An object's listeners live on the object itself (in its private-elements table, under a key no script can name), not in a table of
     * the hub: a hub-wide map held every node that ever got a listener, removed from the page or not, and through the `__reactFiber$`
     * property of its wrapper whole detached React trees (NYT grew by about 7 MB a second this way).
     */
    private val listenersKey = PrivateKey("eventListeners")
    @Suppress("UNCHECKED_CAST") private fun listenersOf(o: JSObject): ArrayList<Listener>? = o.privates?.get(listenersKey)?.value as ArrayList<Listener>?
    private fun listenersFor(o: JSObject): ArrayList<Listener> = listenersOf(o) ?: ArrayList<Listener>().also { l -> (o.privates ?: HashMap<PrivateKey, Prop>().also { o.privates = it })[listenersKey] = Prop(l, PW) }
    private val protos = HashMap<String, JSObject>()

    // The global owns listeners. Script sees its browsing context's WindowProxy throughout dispatch.
    internal var windowProxy: WindowProxy? = null
    private fun exposed(o: JSObject): JSObject = if (o === r.global) windowProxy ?: o else o

    /** Capture the prelude's prototype before page code can replace the constructor. */
    internal fun registerMessageEvent() {
        val ctor = r.global.get("MessageEvent", r.global) as? JSObject ?: return
        protos["MessageEvent"] = ctor.get("prototype", ctor) as? JSObject ?: return
    }

    fun create(type: String, bubbles: Boolean, cancelable: Boolean, kind: String = "Event", composed: Boolean = false): EventObj =
        EventObj(protos[kind] ?: protos.getValue("Event"), r.nowMillis()).also { it.type = type; it.bubbles = bubbles; it.cancelable = cancelable; it.composed = composed }

    private fun objOf(n: Node): JSObject = wrap(n) as JSObject

    /** `blur`/`focusout` on [old] and `focus`/`focusin` on [new], as a browser fires them when focus moves (focus and blur don't bubble; focusin and focusout do). */
    fun focusMoved(old: Element?, new: Element?, trusted: Boolean = false) {
        fun fire(type: String, bubbles: Boolean, t: Element, related: Element?) {
            val e = create(type, bubbles, false, "FocusEvent", composed = true); e.trusted = trusted
            e.relatedTarget = if (related != null) wrap(related) else JSNull
            dispatch(objOf(t), e)
        }
        if (old != null) { fire("blur", false, old, new); fire("focusout", true, old, new) }
        if (new != null) { fire("focus", false, new, old); fire("focusin", true, new, old) }
    }

    /** `keydown`/`keypress`/`keyup` for [key] at [target]; true if a listener called preventDefault. */
    fun key(type: String, target: Element, key: String, code: String, keyCode: Int, trusted: Boolean = false): Boolean {
        val e = create(type, true, true, "KeyboardEvent", composed = true); e.trusted = trusted
        e.defineData("key", key, PWEC); e.defineData("code", code, PWEC)
        e.defineData("keyCode", keyCode.toDouble(), PWEC); e.defineData("which", keyCode.toDouble(), PWEC); e.defineData("charCode", if (type == "keypress") keyCode.toDouble() else 0.0, PWEC)
        for (m in listOf("ctrlKey", "shiftKey", "altKey", "metaKey", "repeat", "isComposing")) e.defineData(m, false, PWEC)
        e.defineData("location", 0.0, PWEC)
        dispatch(objOf(target), e)
        return e.defaultPrevented
    }

    /** An `input` event after the user changed a field's text ([inputType] "insertText", "deleteContentBackward"...). */
    fun input(target: Element, inputType: String, data: String?, trusted: Boolean = false) {
        val e = create("input", true, false, "InputEvent", composed = true); e.trusted = trusted
        e.defineData("inputType", inputType, PWEC); e.defineData("data", data ?: JSNull, PWEC); e.defineData("isComposing", false, PWEC)
        dispatch(objOf(target), e)
    }

    /** A plain event (`change`, ...) at [target]. */
    fun simple(type: String, target: Element, bubbles: Boolean = true, cancelable: Boolean = false, trusted: Boolean = false): Boolean = dispatch(objOf(target), create(type, bubbles, cancelable).also { it.trusted = trusted })

    /** The `submit` event of [form] with the control that submitted it; true if the submission may go on (not cancelled). */
    fun submit(form: Element, submitter: Element?, trusted: Boolean = false): Boolean {
        val e = create("submit", true, true, "SubmitEvent"); e.trusted = trusted
        e.defineData("submitter", if (submitter != null) wrap(submitter) else JSNull, PWEC)
        return dispatch(objOf(form), e)
    }

    /**
     * One entry of an event path (DOM Standard 2.9 "event path"): where listeners are looked for, the target they see when it differs from the real one
     * ([adjusted], non-null only where the event is "at target": the real target, or a shadow host standing for it), and whether the entry is the root of a
     * closed shadow tree or a slot in one (`composedPath()` hides what a closed tree keeps private).
     */
    internal class PathItem(val obj: JSObject, val adjusted: JSObject?, val rootOfClosedTree: Boolean, val slotInClosedTree: Boolean)

    private fun nodeObj(n: Node): JSObject = wrap(n) as JSObject
    /** The DOM's "retarget": [a], or the host of the shadow tree it is in, repeatedly, until it is in a tree that contains [b] (shadow-including). */
    private fun retarget(a0: Node?, b: Node?): Node? {
        var a = a0
        while (a != null) {
            val root = a.treeRoot()
            if (root !is ShadowRoot) return a
            var x: Node? = b
            while (x != null && x !== root) x = x.parent ?: (x as? ShadowRoot)?.host
            if (x === root) return a
            a = root.host
        }
        return null
    }
    private fun closedRoot(n: Node) = n is ShadowRoot && n.mode == "closed"

    /** The event path of [ev] at [target] ([ev] itself says whether it is composed), as the DOM Standard's dispatch algorithm builds it. */
    private fun buildPath(target: JSObject, ev: EventObj): ArrayList<PathItem> {
        val path = ArrayList<PathItem>()
        if (target !is NodeObj) { path.add(PathItem(target, target, false, false)); return path }
        val tnode = target.node
        val related = (ev.relatedTarget as? NodeObj)?.node
        path.add(PathItem(target, target, closedRoot(tnode), false))
        if (tnode is app.palladium.engine.dom.Document && ev.type != "load") path.add(PathItem(r.global, null, false, false))   // the document's parent is the window
        var slotInClosed = false
        var slottable: Node? = if (tnode.assignedSlotNode() != null) tnode else null
        val plain = (tnode.document?.shadowCount ?: 0) == 0
        var cur: Node = tnode   // the spec's `target` variable: moves to a shadow host when the path leaves a shadow tree
        fun parentOf(n: Node): Node? = n.assignedSlotNode() ?: if (n is ShadowRoot) (if (!ev.composed && n === tnode.treeRoot()) null else n.host) else n.parent
        var parent: Node? = parentOf(tnode)
        while (parent != null) {
            if (slottable != null) { slottable = null; slotInClosed = (parent.treeRoot() as? ShadowRoot)?.mode == "closed" }
            if (parent.assignedSlotNode() != null) slottable = parent
            var inTree = plain   // without shadow roots every ancestor is in the target's tree
            if (!plain) run { var x: Node? = parent; val root = cur.treeRoot(); while (x != null) { if (x === root) { inTree = true; break }; x = x.parent ?: (x as? ShadowRoot)?.host } }
            if (inTree) path.add(PathItem(nodeObj(parent), null, closedRoot(parent), slotInClosed))
            else if (parent === related) parent = null
            else { cur = parent; path.add(PathItem(nodeObj(parent), nodeObj(parent), closedRoot(parent), slotInClosed)) }
            if (parent != null) {
                if (parent is app.palladium.engine.dom.Document) { if (ev.type != "load") path.add(PathItem(r.global, null, false, false)); parent = null }
                else parent = parentOf(parent)
            }
            slotInClosed = false
        }
        return path
    }

    /** `composedPath()` while [ev] is dispatched: the path as seen from `currentTarget`, without what a closed shadow tree hides (DOM Standard "composedPath"). */
    internal fun composedPath(ev: EventObj): List<JSObject> {
        val path = ev.path; val cur = ev.currentTarget
        if (path.isEmpty() || cur !is JSObject) return emptyList()
        var idx = -1; var hidden = 0
        run { var i = path.size - 1; while (i >= 0) { if (path[i].rootOfClosedTree) hidden++; if (path[i].obj === cur) { idx = i; return@run }; if (path[i].slotInClosedTree) hidden--; i-- } }
        if (idx < 0) return emptyList()
        val out = ArrayList<JSObject>()
        var level = hidden; var max = hidden
        for (i in idx - 1 downTo 0) {
            if (path[i].rootOfClosedTree) level++
            if (level <= max) out.add(0, path[i].obj)
            if (path[i].slotInClosedTree) { level--; if (level < max) max = level }
        }
        out.add(cur)
        level = hidden; max = hidden
        for (i in idx + 1 until path.size) {
            if (path[i].slotInClosedTree) level++
            if (level <= max) out.add(path[i].obj)
            if (path[i].rootOfClosedTree) { level--; if (level < max) max = level }
        }
        return out
    }

    /** One listener: its error (or an engine fault) is reported and the other listeners still run. */
    private fun call(o: JSObject, cb: Any?, ev: EventObj, args: Array<Any?> = arrayOf(ev), handler: Boolean = false) {
        r.isolate {
            when {
                // an on<type> handler returning false cancels the event (onerror: returning true marks the error handled)
                JS.isCallable(cb) -> { val v = r.call(cb, exposed(o), args); if (handler && ev.cancelable && v == (args === ev.handlerArgs)) ev.defaultPrevented = true }
                cb is JSObject -> { val h = cb.get("handleEvent", cb); if (JS.isCallable(h)) r.call(h, cb, args) }
            }
        }
    }

    private fun invoke(o: JSObject, ev: EventObj, capture: Boolean?) {
        ev.currentTarget = o
        val ls = listenersOf(o)?.filter { it.type == ev.type && !it.removed && (capture == null || it.capture == capture) } ?: emptyList()
        for (l in ls) {
            if (l.removed) continue
            if (l.once) { l.removed = true; listenersOf(o)?.remove(l) }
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

    /**
     * Dispatch [ev] at [target]; returns false if a listener called preventDefault on a cancelable event. The path crosses shadow roots as the event's
     * `composed` flag allows, listeners see `target` (and `relatedTarget`) retargeted to their own tree, and an entry that is the target itself or a host
     * standing for it is "at target": its capture listeners run in the capture pass, the others in the bubble pass (also for events that don't bubble).
     */
    fun dispatch(target: JSObject, ev: EventObj): Boolean {
        if (ev.dispatching) throw r.makeException(r.errorProto, "InvalidStateError: event is already being dispatched")
        ev.dispatching = true; ev.stopped = false; ev.stoppedNow = false; ev.target = target
        val related0 = ev.relatedTarget
        try {
            val path = buildPath(target, ev)
            ev.path = path
            // the target (and relatedTarget) each entry shows its listeners: those of the nearest entry at or before it that is at target
            val shownTarget = arrayOfNulls<JSObject>(path.size); val shownRelated = arrayOfNulls<Any>(path.size)
            val relatedNode = (related0 as? NodeObj)?.node
            run { var t: JSObject = target
                for (i in path.indices) {
                    path[i].adjusted?.let { a -> t = a }
                    shownTarget[i] = t
                    // relatedTarget is retargeted against each entry itself (the window counts as outside every tree)
                    if (relatedNode != null) shownRelated[i] = retarget(relatedNode, (path[i].obj as? NodeObj)?.node)?.let { x -> nodeObj(x) } ?: JSNull else shownRelated[i] = related0
                } }
            fun show(i: Int) { ev.target = shownTarget[i]; ev.relatedTarget = shownRelated[i] ?: JSNull }
            for (i in path.size - 1 downTo 0) { if (ev.stopped) break; ev.phase = if (path[i].adjusted != null) 2 else 1; show(i); invoke(path[i].obj, ev, true) }
            for (i in path.indices) {
                if (ev.stopped) break
                if (path[i].adjusted != null) ev.phase = 2 else { if (!ev.bubbles) continue; ev.phase = 3 }
                show(i); invoke(path[i].obj, ev, false)
            }
            // the last target a listener saw stays, unless it was inside a shadow tree: then it is hidden again (the DOM's "clear targets")
            val clear = path.lastOrNull { it.adjusted != null }?.adjusted.let { a -> a is NodeObj && a.node.treeRoot() is ShadowRoot } || (relatedNode != null && relatedNode.treeRoot() is ShadowRoot)
            if (clear) { ev.target = JSNull; ev.relatedTarget = JSNull } else ev.relatedTarget = related0
        } finally { ev.phase = 0; ev.currentTarget = JSNull; ev.dispatching = false; ev.path = emptyList() }
        return !ev.defaultPrevented
    }

    private fun targetOf(t: Any?): JSObject = if (t is WindowProxy) (t.targetGlobal() ?: r.global) else t as? JSObject ?: r.global
    private fun optBool(o: Any?, k: String): Boolean = (o as? JSObject)?.let { JS.toBoolean(it.get(k, it)) } ?: false

    /** Define addEventListener/removeEventListener/dispatchEvent on [holder] (a prototype, or the global). */
    fun installTargetMethods(holder: JSObject) = with(r) {
        method(holder, "addEventListener", 2) { t, a, _ ->
            val cb = a.arg(1)
            if (cb is JSObject) {
                val o = targetOf(t); val type = JS.toStringSafe(a.arg(0))
                val capture = if (a.arg(2) is JSObject) optBool(a.arg(2), "capture") else JS.toBoolean(a.arg(2))
                val list = listenersFor(o)
                if (list.none { it.type == type && it.cb === cb && it.capture == capture }) list.add(Listener(type, cb, capture, optBool(a.arg(2), "once")))
            }
            Undefined
        }
        method(holder, "removeEventListener", 2) { t, a, _ ->
            val o = targetOf(t); val type = JS.toStringSafe(a.arg(0))
            val capture = if (a.arg(2) is JSObject) optBool(a.arg(2), "capture") else JS.toBoolean(a.arg(2))
            listenersOf(o)?.firstOrNull { it.type == type && it.cb === a.arg(1) && it.capture == capture }?.let { it.removed = true; listenersOf(o)?.remove(it) }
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
        getter(base, "target") { t, _, _ -> (ev(t).target as? JSObject)?.let(::exposed) ?: JSNull }
        getter(base, "srcElement") { t, _, _ -> (ev(t).target as? JSObject)?.let(::exposed) ?: JSNull }
        getter(base, "currentTarget") { t, _, _ -> (ev(t).currentTarget as? JSObject)?.let(::exposed) ?: JSNull }
        getter(base, "bubbles") { t, _, _ -> ev(t).bubbles }
        getter(base, "cancelable") { t, _, _ -> ev(t).cancelable }
        getter(base, "defaultPrevented") { t, _, _ -> ev(t).defaultPrevented }
        getter(base, "eventPhase") { t, _, _ -> ev(t).phase.toDouble() }
        getter(base, "timeStamp") { t, _, _ -> ev(t).time }
        getter(base, "isTrusted") { t, _, _ -> ev(t).trusted }
        method(base, "preventDefault", 0) { t, _, _ -> ev(t).let { if (it.cancelable) it.defaultPrevented = true }; Undefined }
        method(base, "stopPropagation", 0) { t, _, _ -> ev(t).stopped = true; Undefined }
        method(base, "stopImmediatePropagation", 0) { t, _, _ -> ev(t).let { it.stopped = true; it.stoppedNow = true }; Undefined }
        getter(base, "composed") { t, _, _ -> ev(t).composed }
        method(base, "composedPath", 0) { t, _, _ -> newArray(composedPath(ev(t)).map(::exposed)) }

        fun define(name: String, parent: JSObject) {
            val proto = if (name == "Event") base else JSObject(parent)
            protos[name] = proto
            val c = ctor(name, 1, proto) { _, a, nt ->
                if (nt == null) throw typeError("Failed to construct '$name': Please use the 'new' operator")
                val e = EventObj(protoFromCtor(nt, proto), nowMillis()); e.type = JS.toStringSafe(a.arg(0))
                (a.arg(1) as? JSObject)?.let { init ->
                    e.bubbles = JS.toBoolean(init.get("bubbles", init)); e.cancelable = JS.toBoolean(init.get("cancelable", init)); e.composed = JS.toBoolean(init.get("composed", init))
                    for (k in init.ownKeys()) if (k is String && k != "bubbles" && k != "cancelable" && k != "composed" && init.isEnumerableOwn(k)) {
                        val v = init.get(k, init)
                        if (k == "relatedTarget" && (v is NodeObj || JS.isNullish(v))) { e.relatedTarget = if (v is NodeObj) v else JSNull } else e.defineData(k, v, PWEC)
                    }
                }
                e
            }
            for ((k, v) in listOf("NONE" to 0.0, "CAPTURING_PHASE" to 1.0, "AT_TARGET" to 2.0, "BUBBLING_PHASE" to 3.0)) if (name == "Event") c.defineData(k, v, 0)
        }
        define("Event", base)
        for (n in listOf("CustomEvent", "UIEvent", "ErrorEvent", "PromiseRejectionEvent", "PopStateEvent", "HashChangeEvent")) define(n, base)
        for (n in listOf("MouseEvent", "KeyboardEvent", "FocusEvent", "InputEvent")) define(n, protos.getValue("UIEvent"))
        define("SubmitEvent", base)
        define("PointerEvent", protos.getValue("MouseEvent"))
        for (n in listOf("MouseEvent", "FocusEvent")) getter(protos.getValue(n), "relatedTarget") { t, _, _ -> ev(t).relatedTarget }
        getter(protos.getValue("CustomEvent"), "detail") { t, _, _ -> (t as JSObject).getOwnProperty("detail")?.value ?: JSNull }
        // the legacy initializers (document.createEvent('MouseEvents').initMouseEvent(...)) and the class names Object.prototype.toString reports
        for ((n, p) in protos) if (p.getOwnProperty(symToStringTag) == null) p.defineData(symToStringTag, n, PC)
        fun initBase(t: Any?, a: Array<Any?>) { val e = ev(t); if (e.dispatching) return; e.type = JS.toStringSafe(a.arg(0)); e.bubbles = JS.toBoolean(a.arg(1)); e.cancelable = JS.toBoolean(a.arg(2)) }
        method(protos.getValue("Event"), "initEvent", 1) { t, a, _ -> initBase(t, a); Undefined }
        method(protos.getValue("UIEvent"), "initUIEvent", 1) { t, a, _ -> initBase(t, a); ev(t).defineData("detail", a.arg(4).let { if (it === Undefined) 0.0 else it }, PWEC); Undefined }
        method(protos.getValue("CustomEvent"), "initCustomEvent", 1) { t, a, _ -> initBase(t, a); ev(t).defineData("detail", a.arg(3).let { if (it === Undefined) JSNull else it }, PWEC); Undefined }
        method(protos.getValue("MouseEvent"), "initMouseEvent", 1) { t, a, _ ->
            initBase(t, a); val e = ev(t)
            for ((i, k) in listOf("detail", "screenX", "screenY", "clientX", "clientY").withIndex()) e.defineData(k, a.arg(4 + i).let { if (it === Undefined) 0.0 else JS.toNumber(it) }, PWEC)
            for ((i, k) in listOf("ctrlKey", "altKey", "shiftKey", "metaKey").withIndex()) e.defineData(k, JS.toBoolean(a.arg(9 + i)), PWEC)
            e.defineData("button", a.arg(13).let { if (it === Undefined) 0.0 else JS.toNumber(it) }, PWEC)
            if (a.arg(14) is NodeObj) e.relatedTarget = a.arg(14)
            Undefined
        }
        installTargetMethods(global)
    }
}
