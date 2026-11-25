package app.palladium.engine.js.dom

import app.palladium.engine.js.*

/**
 * The structured clone algorithm (HTML's StructuredSerialize/Deserialize in one step): a deep copy of [value] made with [target]'s intrinsics,
 * as `postMessage` between frames (each has its own realm) and `structuredClone()` need. Handles primitives, wrapper objects, `Date`,
 * `RegExp`, `Array`, plain objects (own enumerable string keys), `Map`, `Set`, `Error`, `ArrayBuffer` and typed arrays, with cycles and shared
 * references kept. Functions, symbols, DOM nodes, windows and proxies throw a `DataCloneError`.
 */
class StructuredClone(private val from: Realm, private val target: Realm) {
    private val seen = java.util.IdentityHashMap<Any, Any?>()
    private var budget = 200_000

    private fun fail(what: String): Nothing = throw target.domError("$what could not be cloned.", "DataCloneError")

    private fun ctor(name: String): JSObject = target.global.get(name, target.global) as? JSObject ?: fail(name)
    private fun make(name: String, vararg args: Any?): JSObject = target.construct(ctor(name), arrayOf(*args)) as JSObject

    fun clone(v: Any?): Any? {
        if (v !is JSObject) return when (v) {
            is JSSymbol -> fail("Symbol(${v.description ?: ""})")
            else -> v   // undefined, null, booleans, numbers, strings, bigints are immutable values
        }
        seen[v]?.let { return it }
        if (--budget < 0) fail("A value with too many parts")
        return when {
            v is JSFunctionBase -> fail("A function")
            v is JSProxy || v is WindowProxy || v is NodeObj -> fail("An object")
            v is JSBoxed -> JSBoxed(target.wrapPrimitive(v.value).proto, v.value).also { seen[v] = it }
            v is JSDate -> make("Date", v.time).also { seen[v] = it }
            v is JSRegExp -> make("RegExp", v.source, v.flags).also { seen[v] = it }
            v is JSArrayBuffer -> make("ArrayBuffer", v.data.size.toDouble()).also { b -> seen[v] = b; System.arraycopy(v.data, 0, (b as JSArrayBuffer).data, 0, v.data.size) }
            v is JSTypedArray -> {
                val buf = clone(v.buffer) as JSArrayBuffer
                make(v.kind.jsName, buf, v.byteOffset.toDouble(), v.length.toDouble()).also { seen[v] = it }
            }
            v is JSMap -> {
                val m = make("Map"); seen[v] = m
                val set = m.get("set", m)
                v.table.forEachLive { e -> target.call(set, m, arrayOf(clone(e.key), clone(e.value))) }
                m
            }
            v is JSSet -> {
                val s = make("Set"); seen[v] = s
                val add = s.get("add", s)
                v.table.forEachLive { e -> target.call(add, s, arrayOf(clone(e.key))) }
                s
            }
            v is JSError -> {
                val name = (v.get("name", v) as? String)?.takeIf { it in ERRORS } ?: "Error"
                val e = make(name, JS.toStringSafe(v.get("message", v))); seen[v] = e
                v.get("stack", v).let { st -> if (st is String) e.defineData("stack", st, PWC) }
                e
            }
            v is JSArray -> {
                val a = target.newArray(); seen[v] = a
                for (i in 0 until v.length.toInt()) a.dense.add(clone(v.getIndex(i)))
                a
            }
            v.className == "Object" || v.javaClass == JSObject::class.java -> {
                val o = JSObject(target.objectProto, target.emptyShape); seen[v] = o
                for (k in v.ownKeys()) {
                    if (k !is String || !v.isEnumerableOwn(k)) continue
                    o.put(k, clone(v.get(k, v)))
                }
                o
            }
            else -> fail("An object of type ${v.className}")
        }
    }

    companion object {
        private val ERRORS = setOf("Error", "EvalError", "RangeError", "ReferenceError", "SyntaxError", "TypeError", "URIError")
    }
}
