package app.palladium.engine.js

import java.util.WeakHashMap

/** Insertion-ordered hash table whose iterators survive concurrent mutation. */
class OrderedTable {
    class Entry(@JvmField val key: Any?, @JvmField var value: Any?) {
        @JvmField var next: Entry? = null
        @JvmField var prev: Entry? = null
        @JvmField var removed = false
    }
    val head = Entry(null, null)
    private var tail = head
    private val map = HashMap<Any?, Entry>()
    val size: Int get() = map.size

    private fun norm(k: Any?): Any? = if (k is Double && k == 0.0) 0.0 else k

    fun find(k: Any?): Entry? = map[norm(k)]
    fun has(k: Any?) = map.containsKey(norm(k))
    fun get(k: Any?): Any? = map[norm(k)]?.value ?: Undefined
    fun put(k: Any?, v: Any?) {
        val nk = norm(k)
        val e = map[nk]
        if (e != null) { e.value = v; return }
        val n = Entry(nk, v)
        n.prev = tail; tail.next = n; tail = n
        map[nk] = n
    }
    fun remove(k: Any?): Boolean {
        val e = map.remove(norm(k)) ?: return false
        unlink(e); return true
    }
    private fun unlink(e: Entry) {
        e.removed = true
        val p = e.prev!!; val n = e.next
        p.next = n
        if (n != null) n.prev = p else tail = p
    }
    fun clear() {
        var e = head.next
        while (e != null) { e.removed = true; e.prev = head; e = e.next }
        head.next = null; tail = head; map.clear()
    }
    /** Next live entry after [cur] (which may have been removed since). */
    fun after(cur: Entry): Entry? {
        var c = cur
        while (c.removed) c = c.prev!!
        return c.next
    }
    inline fun forEachLive(f: (Entry) -> Unit) {
        var e = after(head)
        while (e != null) { f(e); e = after(e) }
    }
    fun keys(): List<Any?> { val out = ArrayList<Any?>(size); forEachLive { out.add(it.key) }; return out }
}

class JSMap(proto: JSObject?) : JSObject(proto) { val table = OrderedTable(); override val className get() = "Map" }
class JSSet(proto: JSObject?) : JSObject(proto) { val table = OrderedTable(); override val className get() = "Set" }
class JSWeakMap(proto: JSObject?) : JSObject(proto) { val map = WeakHashMap<Any, Any?>(); override val className get() = "WeakMap" }
class JSWeakSet(proto: JSObject?) : JSObject(proto) { val map = WeakHashMap<Any, Boolean>(); override val className get() = "WeakSet" }
class JSWeakRef(proto: JSObject?, val target: Any) : JSObject(proto) { override val className get() = "WeakRef" }
class JSCollectionIterator(proto: JSObject?, val table: OrderedTable, val kind: Int) : JSObject(proto) {
    var cursor: OrderedTable.Entry? = table.head
    override val className get() = "Collection Iterator"
}

object CollectionBuiltins {
    fun install(r: Realm) = with(r) {
        val mapProto = JSObject(objectProto)
        val setProto = JSObject(objectProto)
        val mapIterProto = JSObject(iteratorProto)
        val setIterProto = JSObject(iteratorProto)

        fun canBeHeldWeakly(v: Any?) = v is JSObject || (v is JSSymbol && v.registryKey == null)

        fun thisMap(t: Any?, m: String): JSMap = t as? JSMap ?: throw typeError("Method Map.prototype.$m called on incompatible receiver ${objectLabel(t)}")
        fun thisSet(t: Any?, m: String): JSSet = t as? JSSet ?: throw typeError("Method Set.prototype.$m called on incompatible receiver ${objectLabel(t)}")

        // ---------------------------------------------------------------- Map
        val M = ctor("Map", 0, mapProto) { _, a, nt ->
            if (nt == null) throw typeError("Constructor Map requires 'new'")
            val m = JSMap(protoFromCtor(nt, mapProto))
            val iterable = a.arg(0)
            if (!JS.isNullish(iterable)) {
                val adder = m.get("set", m)
                if (!JS.isCallable(adder)) throw typeError("'${JS.toStringSafe(adder)}' returned for property 'set' of object '#<Map>' is not a function")
                vm.iterate(iterable) { item ->
                    if (item !is JSObject) throw typeError("Iterator value ${JS.toStringSafe(item)} is not an entry object")
                    call(adder, m, arrayOf(item.get("0", item), item.get("1", item))); true
                }
            }
            m
        }
        M.defineAccessor(symSpecies, native("get [Symbol.species]", 0) { t, _, _ -> t }, Undefined, PC)
        method(M, "groupBy", 2) { _, a, _ ->
            val fn = fnArg(a.arg(1), "groupBy")
            val res = JSMap(mapProto); var k = 0.0
            vm.iterate(a.arg(0)) { v ->
                val key = call(fn, Undefined, arrayOf(v, k++))
                val cur = res.table.find(key)
                if (cur == null) res.table.put(key, newArray(listOf(v))) else (cur.value as JSArray).dense.add(v)
                true
            }
            res
        }
        method(mapProto, "get", 1) { t, a, _ -> thisMap(t, "get").table.get(a.arg(0)) }
        method(mapProto, "set", 2) { t, a, _ -> thisMap(t, "set").table.put(a.arg(0), a.arg(1)); t }
        method(mapProto, "getOrInsert", 2) { t, a, _ -> val m = thisMap(t, "getOrInsert"); val e = m.table.find(a.arg(0)); if (e != null) e.value else { m.table.put(a.arg(0), a.arg(1)); a.arg(1) } }
        method(mapProto, "getOrInsertComputed", 2) { t, a, _ ->
            val m = thisMap(t, "getOrInsertComputed"); if (!JS.isCallable(a.arg(1))) throw typeError("${JS.toStringSafe(a.arg(1))} is not a function")
            val key = a.arg(0).let { if (it is Double && it == 0.0) 0.0 else it }
            val e = m.table.find(key); if (e != null) return@method e.value
            val v = call(a.arg(1), Undefined, arrayOf(key)); m.table.put(key, v); v
        }
        method(mapProto, "has", 1) { t, a, _ -> thisMap(t, "has").table.has(a.arg(0)) }
        method(mapProto, "delete", 1) { t, a, _ -> thisMap(t, "delete").table.remove(a.arg(0)) }
        method(mapProto, "clear", 0) { t, _, _ -> thisMap(t, "clear").table.clear(); Undefined }
        getter(mapProto, "size") { t, _, _ -> thisMap(t, "size").table.size.toDouble() }
        method(mapProto, "forEach", 1) { t, a, _ ->
            val m = thisMap(t, "forEach"); val fn = fnArg(a.arg(0), "forEach")
            m.table.forEachLive { e -> call(fn, a.arg(1), arrayOf(e.value, e.key, m)) }
            Undefined
        }
        method(mapProto, "keys", 0) { t, _, _ -> JSCollectionIterator(mapIterProto, thisMap(t, "keys").table, 0) }
        method(mapProto, "values", 0) { t, _, _ -> JSCollectionIterator(mapIterProto, thisMap(t, "values").table, 1) }
        val mapEntries = method(mapProto, "entries", 0) { t, _, _ -> JSCollectionIterator(mapIterProto, thisMap(t, "entries").table, 2) }
        mapProto.defineData(symIterator, mapEntries, PWC)
        mapProto.defineData(symToStringTag, "Map", PC)

        fun iterNext(kindIsMap: Boolean) = { t: Any?, _: Array<Any?>, _: JSObject? ->
            val it = t as? JSCollectionIterator ?: throw typeError("next method called on incompatible receiver ${objectLabel(t)}")
            val cur = it.cursor
            if (cur == null) iterResult(Undefined, true)
            else {
                val n = it.table.after(cur)
                it.cursor = n
                if (n == null) iterResult(Undefined, true)
                else when (it.kind) {
                    0 -> iterResult(n.key, false)
                    1 -> iterResult(if (kindIsMap) n.value else n.key, false)
                    else -> iterResult(newArray(listOf(n.key, if (kindIsMap) n.value else n.key)), false)
                }
            }
        }
        method(mapIterProto, "next", 0, iterNext(true))
        mapIterProto.defineData(symToStringTag, "Map Iterator", PC)
        method(setIterProto, "next", 0, iterNext(false))
        setIterProto.defineData(symToStringTag, "Set Iterator", PC)

        // ---------------------------------------------------------------- Set
        val S = ctor("Set", 0, setProto) { _, a, nt ->
            if (nt == null) throw typeError("Constructor Set requires 'new'")
            val s = JSSet(protoFromCtor(nt, setProto))
            val iterable = a.arg(0)
            if (!JS.isNullish(iterable)) {
                val adder = s.get("add", s)
                if (!JS.isCallable(adder)) throw typeError("'${JS.toStringSafe(adder)}' returned for property 'add' of object '#<Set>' is not a function")
                val fast = adder === setProto.getOwnData("add")
                vm.iterate(iterable) { v -> if (fast) s.table.put(v, v) else call(adder, s, arrayOf(v)); true }
            }
            s
        }
        S.defineAccessor(symSpecies, native("get [Symbol.species]", 0) { t, _, _ -> t }, Undefined, PC)
        method(setProto, "add", 1) { t, a, _ -> thisSet(t, "add").table.put(a.arg(0), a.arg(0)); t }
        method(setProto, "has", 1) { t, a, _ -> thisSet(t, "has").table.has(a.arg(0)) }
        method(setProto, "delete", 1) { t, a, _ -> thisSet(t, "delete").table.remove(a.arg(0)) }
        method(setProto, "clear", 0) { t, _, _ -> thisSet(t, "clear").table.clear(); Undefined }
        getter(setProto, "size") { t, _, _ -> thisSet(t, "size").table.size.toDouble() }
        method(setProto, "forEach", 1) { t, a, _ ->
            val s = thisSet(t, "forEach"); val fn = fnArg(a.arg(0), "forEach")
            s.table.forEachLive { e -> call(fn, a.arg(1), arrayOf(e.key, e.key, s)) }
            Undefined
        }
        val setValues = method(setProto, "values", 0) { t, _, _ -> JSCollectionIterator(setIterProto, thisSet(t, "values").table, 1) }
        setProto.defineData("keys", setValues, PWC)
        method(setProto, "entries", 0) { t, _, _ -> JSCollectionIterator(setIterProto, thisSet(t, "entries").table, 2) }
        setProto.defineData(symIterator, setValues, PWC)
        setProto.defineData(symToStringTag, "Set", PC)

        // ES2025 set algebra on set-like arguments
        class SetLike(val obj: JSObject, val size: Double, val has: Any?, val keys: Any?)
        fun setLike(v: Any?): SetLike {
            if (v !is JSObject) throw typeError("The \"other\" argument must be of type object")
            val n = JS.toNumber(v.get("size", v)); if (n.isNaN()) throw typeError("The 'size' property must be a number")
            val size = JS.toIntegerOrInfinity(n); if (size < 0) throw rangeError("'${JS.toStringSafe(n)}' is an invalid size")
            val has = v.get("has", v); if (!JS.isCallable(has)) throw typeError("The 'has' property must be a function")
            val keys = v.get("keys", v); if (!JS.isCallable(keys)) throw typeError("The 'keys' property must be a function")
            return SetLike(v, size, has, keys)
        }
        fun otherKeys(o: SetLike, f: (Any?) -> Boolean) {
            val it = call(o.keys, o.obj, NO_ARGS) as? JSObject ?: throw typeError("keys() result is not an object")
            val next = it.get("next", it)
            while (true) {
                val res = call(next, it, NO_ARGS) as? JSObject ?: throw typeError("Iterator result is not an object")
                if (JS.toBoolean(res.get("done", res))) return
                if (!f(res.get("value", res))) { val rt = it.get("return", it); if (!JS.isNullish(rt)) call(rt, it, NO_ARGS); return }
            }
        }
        fun newSet(keys: Collection<Any?>): JSSet { val s = JSSet(setProto); for (k in keys) s.table.put(k, k); return s }
        fun otherHas(o: SetLike, k: Any?) = JS.toBoolean(call(o.has, o.obj, arrayOf(k)))
        method(setProto, "union", 1) { t, a, _ ->
            val s = thisSet(t, "union"); val o = setLike(a.arg(0)); val res = newSet(s.table.keys())
            otherKeys(o) { res.table.put(it, it); true }; res
        }
        method(setProto, "intersection", 1) { t, a, _ ->
            val s = thisSet(t, "intersection"); val o = setLike(a.arg(0)); val res = JSSet(setProto)
            if (s.table.size <= o.size) { for (k in s.table.keys()) if (otherHas(o, k)) res.table.put(k, k) }
            else otherKeys(o) { if (s.table.has(it)) res.table.put(it, it); true }
            res
        }
        method(setProto, "difference", 1) { t, a, _ ->
            val s = thisSet(t, "difference"); val o = setLike(a.arg(0)); val res = newSet(s.table.keys())
            if (s.table.size <= o.size) { for (k in s.table.keys()) if (otherHas(o, k)) res.table.remove(k) }
            else otherKeys(o) { res.table.remove(it); true }
            res
        }
        method(setProto, "symmetricDifference", 1) { t, a, _ ->
            val s = thisSet(t, "symmetricDifference"); val o = setLike(a.arg(0)); val res = newSet(s.table.keys())
            otherKeys(o) { if (s.table.has(it)) res.table.remove(it) else res.table.put(it, it); true }; res
        }
        method(setProto, "isSubsetOf", 1) { t, a, _ ->
            val s = thisSet(t, "isSubsetOf"); val o = setLike(a.arg(0))
            if (s.table.size > o.size) false else s.table.keys().all { otherHas(o, it) }
        }
        method(setProto, "isSupersetOf", 1) { t, a, _ ->
            val s = thisSet(t, "isSupersetOf"); val o = setLike(a.arg(0))
            if (s.table.size < o.size) false else { var ok = true; otherKeys(o) { if (!s.table.has(it)) { ok = false; false } else true }; ok }
        }
        method(setProto, "isDisjointFrom", 1) { t, a, _ ->
            val s = thisSet(t, "isDisjointFrom"); val o = setLike(a.arg(0))
            if (s.table.size <= o.size) s.table.keys().none { otherHas(o, it) }
            else { var ok = true; otherKeys(o) { if (s.table.has(it)) { ok = false; false } else true }; ok }
        }

        // ---------------------------------------------------------------- WeakMap / WeakSet / WeakRef
        val wmProto = JSObject(objectProto)
        ctor("WeakMap", 0, wmProto) { _, a, nt ->
            if (nt == null) throw typeError("Constructor WeakMap requires 'new'")
            val m = JSWeakMap(protoFromCtor(nt, wmProto))
            val iterable = a.arg(0)
            if (!JS.isNullish(iterable)) {
                val adder = m.get("set", m)
                vm.iterate(iterable) { item ->
                    if (item !is JSObject) throw typeError("Iterator value ${JS.toStringSafe(item)} is not an entry object")
                    call(adder, m, arrayOf(item.get("0", item), item.get("1", item))); true
                }
            }
            m
        }
        fun thisWM(t: Any?) = t as? JSWeakMap ?: throw typeError("Method WeakMap.prototype method called on incompatible receiver ${objectLabel(t)}")
        method(wmProto, "get", 1) { t, a, _ -> val m = thisWM(t); val k = a.arg(0); if (k == null || !canBeHeldWeakly(k)) Undefined else if (m.map.containsKey(k!!)) m.map[k] else Undefined }
        method(wmProto, "getOrInsert", 2) { t, a, _ -> val m = thisWM(t); val k = a.arg(0); if (!canBeHeldWeakly(k)) throw typeError("Invalid value used as weak map key"); if (m.map.containsKey(k!!)) m.map[k] else { m.map[k] = a.arg(1); a.arg(1) } }
        method(wmProto, "getOrInsertComputed", 2) { t, a, _ ->
            val m = thisWM(t); val k = a.arg(0); if (!canBeHeldWeakly(k)) throw typeError("Invalid value used as weak map key")
            if (!JS.isCallable(a.arg(1))) throw typeError("${JS.toStringSafe(a.arg(1))} is not a function")
            if (m.map.containsKey(k!!)) return@method m.map[k]
            val v = call(a.arg(1), Undefined, arrayOf(k)); m.map[k] = v; v
        }
        method(wmProto, "set", 2) { t, a, _ -> val m = thisWM(t); val k = a.arg(0); if (!canBeHeldWeakly(k)) throw typeError("Invalid value used as weak map key"); m.map[k!!] = a.arg(1); t }
        method(wmProto, "has", 1) { t, a, _ -> val m = thisWM(t); val k = a.arg(0); canBeHeldWeakly(k) && m.map.containsKey(k!!) }
        method(wmProto, "delete", 1) { t, a, _ -> val m = thisWM(t); val k = a.arg(0); canBeHeldWeakly(k) && m.map.containsKey(k!!).also { if (it) m.map.remove(k) } }
        wmProto.defineData(symToStringTag, "WeakMap", PC)

        val wsProto = JSObject(objectProto)
        ctor("WeakSet", 0, wsProto) { _, a, nt ->
            if (nt == null) throw typeError("Constructor WeakSet requires 'new'")
            val s = JSWeakSet(protoFromCtor(nt, wsProto))
            val iterable = a.arg(0)
            if (!JS.isNullish(iterable)) {
                val adder = s.get("add", s)
                vm.iterate(iterable) { v -> call(adder, s, arrayOf(v)); true }
            }
            s
        }
        fun thisWS(t: Any?) = t as? JSWeakSet ?: throw typeError("Method WeakSet.prototype method called on incompatible receiver ${objectLabel(t)}")
        method(wsProto, "add", 1) { t, a, _ -> val s = thisWS(t); val k = a.arg(0); if (!canBeHeldWeakly(k)) throw typeError("Invalid value used in weak set"); s.map[k!!] = true; t }
        method(wsProto, "has", 1) { t, a, _ -> val s = thisWS(t); val k = a.arg(0); canBeHeldWeakly(k) && s.map.containsKey(k!!) }
        method(wsProto, "delete", 1) { t, a, _ -> val s = thisWS(t); val k = a.arg(0); canBeHeldWeakly(k) && (s.map.remove(k!!) != null) }
        wsProto.defineData(symToStringTag, "WeakSet", PC)

        val wrProto = JSObject(objectProto)
        ctor("WeakRef", 1, wrProto) { _, a, nt ->
            if (nt == null) throw typeError("Constructor WeakRef requires 'new'")
            val tg = a.arg(0); if (!canBeHeldWeakly(tg)) throw typeError("WeakRef: invalid target")
            JSWeakRef(protoFromCtor(nt, wrProto), tg!!)
        }
        method(wrProto, "deref", 0) { t, _, _ -> (t as? JSWeakRef ?: throw typeError("WeakRef.prototype.deref called on incompatible receiver")).target }
        wrProto.defineData(symToStringTag, "WeakRef", PC)

        val frProto = JSObject(objectProto)
        ctor("FinalizationRegistry", 1, frProto) { _, a, nt ->
            if (nt == null) throw typeError("Constructor FinalizationRegistry requires 'new'")
            fnArg(a.arg(0), "FinalizationRegistry")
            JSObject(protoFromCtor(nt, frProto))
        }
        method(frProto, "register", 2) { _, _, _ -> Undefined }
        method(frProto, "unregister", 1) { _, _, _ -> false }
        frProto.defineData(symToStringTag, "FinalizationRegistry", PC)
    }
}
