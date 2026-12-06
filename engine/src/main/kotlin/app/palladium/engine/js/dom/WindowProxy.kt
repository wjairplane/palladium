package app.palladium.engine.js.dom

import app.palladium.engine.js.*

/** What a [WindowProxy] stands for: the window a browsing context shows right now. Implemented by the page layer (`FrameContext`). */
interface WindowTarget {
    /** The current window's global object (its script realm is made when it has none yet), or null if the context has no document with scripts. */
    fun globalOrNull(): JSObject?
    /** True if script running in [caller] may touch this window's properties: the same origin (an opaque origin matches only itself). */
    fun accessibleFrom(caller: Realm?): Boolean
    /** The origin of the document shown now, for the SecurityError message. */
    fun originText(): String
    val isClosed: Boolean
    /** `location = url` / `location.href = url` / `location.replace(url)` from another window (allowed across origins). */
    fun navigateFrom(caller: Realm?, url: String)
    /** `window.length` and `window[i]`: the child frames of the document shown now. */
    fun childCount(): Int
    fun childWindow(i: Int): Any?
    /** `window.frames["name"]`: the child frame whose iframe has this `name` (named access works across origins too). */
    fun childWindowNamed(name: String): Any? = null
    /** `window.parent` and `window.top` as [viewer] sees them. */
    fun parentFor(viewer: Realm?): Any?
    fun topFor(viewer: Realm?): Any?
    /** `window.postMessage(data, targetOrigin, transfer)` called from [caller]. */
    fun postMessageFrom(caller: Realm, data: Any?, targetOrigin: String, transfer: List<Any?>)
}

/**
 * The window of a frame, as other windows see it (an iframe's `contentWindow`, `window.frames[i]`, `window.parent` of a nested frame, `event.source`).
 * It is one object for the life of the browsing context: navigating the frame gives it another document and another global, the proxy stays.
 * Same-origin callers get the window's own properties (every operation is forwarded to the current global); other origins only the few
 * names the HTML standard lets through (`postMessage`, `location`, `closed`, `frames`, `length`, `parent`, `top`, `opener`, `window`, `self`,
 * `focus`, `blur`, `close`, and the indexed child frames); anything else throws a `SecurityError`.
 */
class WindowProxy(val target: WindowTarget) : JSObject(null) {
    init { exotic = true; toDict() }
    override val className get() = "Window"

    private var postFn: JSObject? = null
    private var crossLocation: JSObject? = null

    private fun caller(): Realm? = Realm.currentOrNull()
    private fun allowed(): Boolean = target.accessibleFrom(caller())
    /** The global the property operations go to, or null if there is none (a window that was closed, or one that never ran scripts). */
    fun targetGlobal(): JSObject? = target.globalOrNull() ?: detached
    /** The global of a closed frame's document: a window a script still holds keeps its own built-ins (`win.Function`, `win.eval`), as in browsers; nothing else refers to it. */
    @Volatile @JvmField var detached: JSObject? = null

    private fun denied(key: Any): Nothing {
        val r = Realm.current()
        val what = if (key is JSSymbol) key.toString() else key.toString()
        throw r.domError("Blocked a frame with origin \"${callerOrigin()}\" from accessing a cross-origin frame. (property \"$what\" of the window of ${target.originText()})", "SecurityError")
    }
    private fun callerOrigin(): String = (caller()?.hostPage as? OriginHolder)?.originText() ?: "null"

    private fun crossGet(key: Any): Any? {
        val r = Realm.current()
        if (key is JSSymbol) return Undefined
        return when (key as String) {
            "window", "self", "frames" -> this
            "postMessage" -> postFunction(r)
            "location" -> locationFor(r)
            "closed" -> target.isClosed
            "length" -> target.childCount().toDouble()
            "parent" -> target.parentFor(r) ?: JSNull
            "top" -> target.topFor(r) ?: JSNull
            "opener" -> JSNull
            "focus", "blur", "close" -> noop(r, key)
            "then" -> Undefined
            else -> { val i = JS.arrayIndex(key); if (i >= 0 && i < target.childCount()) target.childWindow(i.toInt()) ?: Undefined else target.childWindowNamed(key) ?: denied(key) }
        }
    }
    private val noops = HashMap<String, JSObject>()
    private fun noop(r: Realm, name: String): JSObject = noops.getOrPut(name) { r.native(name, 0) { _, _, _ -> Undefined } }

    /** `win.postMessage(data, targetOrigin, transfer)`: always the same function, bound to this window; the caller is the realm running it. */
    private fun postFunction(r: Realm): JSObject = postFn ?: r.native("postMessage", 1) { _, a, _ ->
        val cr = Realm.current()
        val opt = a.arg(1)
        val origin = JS.toStringSafe((if (opt is JSObject) opt.get("targetOrigin", opt) else opt).let { if (it === Undefined) "/" else it })
        val transfer = (if (opt is JSObject && opt !is JSFunctionBase && a.size < 3) opt.get("transfer", opt) else a.arg(2)).let { t -> if (t is JSArray) t.dense.toList() else emptyList() }
        target.postMessageFrom(cr, a.arg(0), origin, transfer)
        Undefined
    }.also { postFn = it }

    /** What a cross-origin window's `location` offers: assigning `href`, and `replace()`. Reading anything is refused. */
    private fun locationFor(r: Realm): JSObject = crossLocation ?: JSObject(r.objectProto).also { loc ->
        loc.defineAccessor("href", r.native("get href", 0) { _, _, _ -> denied("href") }, r.native("set href", 1) { _, a, _ -> target.navigateFrom(Realm.current(), JS.toStringSafe(a.arg(0))); Undefined }, PE or PC)
        loc.defineData("replace", r.native("replace", 1) { _, a, _ -> target.navigateFrom(Realm.current(), JS.toStringSafe(a.arg(0))); Undefined }, PWC)
        crossLocation = loc
    }

    private fun isCrossKey(key: Any): Boolean = key is String && (key in CROSS_NAMES || JS.arrayIndex(key) >= 0)

    override fun get(key: Any, receiver: Any?): Any? {
        app.palladium.engine.js.JsDebug.windowRead?.invoke(key)
        if (!allowed()) return crossGet(key)
        if (key == "postMessage") return postFunction(Realm.current())
        val g = targetGlobal() ?: return Undefined
        val v = g.get(key, g)
        // window[0] and window.frames[1]: the child frames
        if (v === Undefined && key is String) { val i = JS.arrayIndex(key); if (i >= 0 && i < target.childCount()) return target.childWindow(i.toInt()) ?: Undefined; target.childWindowNamed(key)?.let { return it } }
        return v
    }
    override fun set(key: Any, value: Any?, receiver: Any?): Boolean {
        if (!allowed()) {
            if (key == "location") { target.navigateFrom(caller(), JS.toStringSafe(value)); return true }
            denied(key)
        }
        val g = targetGlobal() ?: return false
        return g.set(key, value, g)
    }
    override fun hasProperty(key: Any): Boolean {
        if (!allowed()) return (isCrossKey(key) && (key !is String || JS.arrayIndex(key) < 0 || JS.arrayIndex(key) < target.childCount())) || (key is String && target.childWindowNamed(key) != null)
        return targetGlobal()?.hasProperty(key) ?: false
    }
    override fun getOwnProperty(key: Any): Prop? {
        if (!allowed()) {
            if (!isCrossKey(key)) { val named = if (key is String) target.childWindowNamed(key) else null; if (named != null) return Prop(named, PC); denied(key) }
            val v = crossGet(key)
            return Prop(v, if (key == "location") PC else PC)
        }
        return targetGlobal()?.getOwnProperty(key)
    }
    override fun defineOwnProperty(key: Any, d: Desc, throwOnFail: Boolean): Boolean {
        if (!allowed()) denied(key)
        return targetGlobal()?.defineOwnProperty(key, d, throwOnFail) ?: false
    }
    override fun delete(key: Any): Boolean {
        if (!allowed()) denied(key)
        return targetGlobal()?.delete(key) ?: true
    }
    override fun ownKeys(): List<Any> {
        if (!allowed()) return CROSS_NAMES.toList() + (0 until target.childCount()).map { it.toString() }
        return targetGlobal()?.ownKeys() ?: emptyList()
    }
    override fun getProto(): JSObject? = if (allowed()) targetGlobal()?.getProto() else null
    override fun setProto(p: JSObject?): Boolean = false
    override fun preventExtensions(): Boolean = false
    override fun isExtensible(): Boolean = true

    companion object {
        val CROSS_NAMES = listOf("window", "self", "location", "close", "closed", "focus", "blur", "frames", "length", "top", "opener", "parent", "postMessage")
    }
}

/** The owner of a realm (a page), as far as the proxy needs to know it: its origin text for messages. */
interface OriginHolder { fun originText(): String }
