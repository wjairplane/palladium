package app.palladium.engine.js

const val PW = 1
const val PE = 2
const val PC = 4
const val PWEC = 7
const val PWC = 5

/** The getter and setter of an accessor property, kept apart so that the millions of data properties of a big page don't each carry two empty fields. */
class Accessor(@JvmField var get: Any?, @JvmField var set: Any?)

class Prop(@JvmField var value: Any?, @JvmField var flags: Int) {
    @JvmField var acc: Accessor? = null
    var getter: Any?
        get() = acc?.get
        set(v) { val a = acc; if (a != null) { a.get = v; if (v == null && a.set == null) acc = null } else if (v != null) acc = Accessor(v, null) }
    var setter: Any?
        get() = acc?.set
        set(v) { val a = acc; if (a != null) { a.set = v; if (v == null && a.get == null) acc = null } else if (v != null) acc = Accessor(null, v) }
    val isAccessor get() = acc != null || (flags and 8) != 0
    val writable get() = flags and PW != 0
    val enumerable get() = flags and PE != 0
    val configurable get() = flags and PC != 0
    companion object {
        fun accessor(g: Any?, s: Any?, flags: Int) = Prop(Undefined, flags or 8).also { it.getter = g ?: Undefined; it.setter = s ?: Undefined }
    }
}

/** Property descriptor for defineProperty: null fields are absent. */
class Desc(var value: Any? = null, var get: Any? = null, var set: Any? = null, var writable: Boolean? = null, var enumerable: Boolean? = null, var configurable: Boolean? = null) {
    val isAccessor get() = get != null || set != null
    val isData get() = value != null || writable != null
}

private val NO_SLOTS = arrayOfNulls<Prop>(0)

open class JSObject(@JvmField var proto: JSObject?) {
    /** Where the named properties are: for a shape ([Shape]) `slots[shape.indexOf(key)]`, in dictionary mode (shape [Shape.DICT]) `dict`. Use [ownProp]/[putProp]/[removeProp], not these. */
    @JvmField var shape: Shape = Shape.EMPTY
    @JvmField var slots: Array<Prop?> = NO_SLOTS
    @JvmField var dict: LinkedHashMap<Any, Prop>? = null
    @JvmField var extensible = true
    open val className: String get() = "Object"
    open val isCallable: Boolean get() = false
    open val isConstructor: Boolean get() = false
    /** Host data slot (DOM node wrappers, internal state). */
    @JvmField var host: Any? = null
    /** Private class elements. */
    var privates: HashMap<PrivateKey, Prop>? = null

    constructor(proto: JSObject?, shape: Shape) : this(proto) { this.shape = shape }

    // ------------------------------------------------------------------ named property storage
    fun ownProp(key: Any): Prop? {
        val d = dict
        if (d != null) return d[key]
        val i = shape.indexOf(key)
        return if (i >= 0) slots[i] else null
    }
    fun putProp(key: Any, p: Prop) {
        val d = dict
        if (d != null) { d[key] = p; return }
        val i = shape.indexOf(key)
        if (i >= 0) { slots[i] = p; return }
        addProp(key, p)
    }
    private fun addProp(key: Any, p: Prop) {
        var s = shape
        if (s === Shape.EMPTY && Shape.ENABLED) s = Realm.currentOrNull()?.emptyShape ?: s
        val next = if (Shape.ENABLED && s !== Shape.EMPTY && !isIndexLike(key)) s.add(key) else null
        if (next == null) { toDict(); dict!![key] = p; return }
        val n = s.count
        if (n == slots.size) slots = slots.copyOf(if (n < 4) 4 else n * 2)
        slots[n] = p; shape = next
    }
    private fun isIndexLike(key: Any) = Shape.isIndexName(key)
    /** Leaves shape mode for good (deletes, index-like names, too many names, exotic objects). */
    fun toDict() {
        if (dict != null) return
        val s = shape
        val m = LinkedHashMap<Any, Prop>(if (s.count < 6) 8 else s.count * 2)
        for (i in 0 until s.count) m[s.keys[i]!!] = slots[i]!!
        dict = m; shape = Shape.DICT; slots = NO_SLOTS
    }
    fun removeProp(key: Any) {
        if (dict == null) {
            val i = shape.indexOf(key)
            if (i < 0) return
            val ns = if (Shape.ENABLED) shape.without(i) else null
            if (ns != null) { val n = shape.count; System.arraycopy(slots, i + 1, slots, i, n - i - 1); slots[n - 1] = null; shape = ns; return }
        }
        toDict(); dict!!.remove(key)
    }
    val propCount: Int get() = dict?.size ?: shape.count
    fun clearProps() { dict = null; shape = Shape.EMPTY; slots = NO_SLOTS }
    /** The names in insertion order (a copy). */
    fun propKeys(): ArrayList<Any> {
        val d = dict
        if (d != null) return ArrayList(d.keys)
        val s = shape; val out = ArrayList<Any>(s.count)
        for (i in 0 until s.count) out.add(s.keys[i]!!)
        return out
    }

    // ------------------------------------------------------------------ internal methods
    open fun getOwnProperty(key: Any): Prop? = ownProp(key)

    open fun defineOwnProperty(key: Any, d: Desc, throwOnFail: Boolean = false): Boolean {
        val cur = getOwnProperty(key)
        if (cur == null) {
            if (!extensible) return fail(throwOnFail, "Cannot define property ${keyStr(key)}, object is not extensible")
            val flags = (if (d.writable == true) PW else 0) or (if (d.enumerable == true) PE else 0) or (if (d.configurable == true) PC else 0)
            val p = if (d.isAccessor) Prop.accessor(d.get, d.set, flags and PW.inv()) else Prop(d.value ?: Undefined, flags)
            putOwn(key, p)
            return true
        }
        if (!cur.configurable) {
            if (d.configurable == true) return fail(throwOnFail, "Cannot redefine property: ${keyStr(key)}")
            if (d.enumerable != null && d.enumerable != cur.enumerable) return fail(throwOnFail, "Cannot redefine property: ${keyStr(key)}")
            if (d.isAccessor != cur.isAccessor && (d.isAccessor || d.isData)) return fail(throwOnFail, "Cannot redefine property: ${keyStr(key)}")
            if (!cur.isAccessor && !cur.writable) {
                if (d.writable == true) return fail(throwOnFail, "Cannot redefine property: ${keyStr(key)}")
                if (d.value != null && !JS.sameValue(d.value, cur.value)) return fail(throwOnFail, "Cannot redefine property: ${keyStr(key)}")
            }
            if (cur.isAccessor && ((d.get != null && d.get !== cur.getter) || (d.set != null && d.set !== cur.setter))) return fail(throwOnFail, "Cannot redefine property: ${keyStr(key)}")
        }
        if (d.isAccessor && !cur.isAccessor) { cur.flags = (cur.flags and (PE or PC)) or 8; cur.value = Undefined; cur.getter = Undefined; cur.setter = Undefined }
        else if (d.isData && cur.isAccessor) { cur.flags = cur.flags and (PE or PC); cur.getter = null; cur.setter = null; cur.value = Undefined }
        d.value?.let { cur.value = it }
        d.get?.let { cur.getter = it }
        d.set?.let { cur.setter = it }
        d.writable?.let { cur.flags = if (it) cur.flags or PW else cur.flags and PW.inv() }
        d.enumerable?.let { cur.flags = if (it) cur.flags or PE else cur.flags and PE.inv() }
        d.configurable?.let { cur.flags = if (it) cur.flags or PC else cur.flags and PC.inv() }
        onPropChanged(key, cur)
        return true
    }
    protected open fun onPropChanged(key: Any, p: Prop) {}
    protected open fun putOwn(key: Any, p: Prop) { putProp(key, p) }

    protected fun fail(t: Boolean, msg: String): Boolean { if (t) throw Realm.current().typeError(msg); return false }
    fun keyStr(k: Any) = if (k is JSSymbol) k.toString() else k.toString()

    open fun hasProperty(key: Any): Boolean {
        var o: JSObject? = this
        while (o != null) { if (o is JSProxy) return o.hasProperty(key); if (o.getOwnProperty(key) != null) return true; o = o.getProto() }
        return false
    }

    open fun get(key: Any, receiver: Any?): Any? {
        var o: JSObject? = this
        while (o != null) {
            if (o is JSProxy && o !== this) return o.get(key, receiver)
            val p = o.getOwnProperty(key)
            if (p != null) {
                if (!p.isAccessor) return p.value
                val g = p.getter
                return if (g is JSObject && g.isCallable) Realm.current().call(g, receiver, NO_ARGS) else Undefined
            }
            o = o.getProto()
        }
        return Undefined
    }

    open fun set(key: Any, value: Any?, receiver: Any?): Boolean {
        // fast path: own writable data property on receiver itself
        if (receiver === this) {
            val own = getOwnProperty(key)
            if (own != null && !own.isAccessor) {
                if (!own.writable) return false
                own.value = value; onPropChanged(key, own); return true
            }
        }
        var o: JSObject? = this
        while (o != null) {
            if (o is JSProxy) return o.set(key, value, receiver)
            val p = o.getOwnProperty(key)
            if (p != null) {
                if (p.isAccessor) {
                    val s = p.setter
                    if (s is JSObject && s.isCallable) { Realm.current().call(s, receiver, arrayOf(value)); return true }
                    return false
                }
                if (!p.writable) return false
                break
            }
            o = o.getProto()
        }
        if (receiver !is JSObject) return false
        val ex = receiver.getOwnProperty(key)
        if (ex != null) {
            if (ex.isAccessor || !ex.writable) return false
            return receiver.defineOwnProperty(key, Desc(value = value))
        }
        return receiver.defineOwnProperty(key, Desc(value, writable = true, enumerable = true, configurable = true))
    }

    open fun delete(key: Any): Boolean {
        val p = getOwnProperty(key) ?: return true
        if (!p.configurable) return false
        removeOwn(key)
        return true
    }
    protected open fun removeOwn(key: Any) { removeProp(key) }

    /** Own property keys: integer indices ascending, then strings in insertion order, then symbols. */
    open fun ownKeys(): List<Any> {
        val all = propKeys()
        var special = false
        for (k in all) if (k !is String || (k.isNotEmpty() && k[0] <= '9' && k[0] >= '0' && JS.arrayIndex(k) >= 0)) { special = true; break }
        if (!special) return all
        // integer indices ascending first, then strings in insertion order, then symbols
        val ints = ArrayList<String>(); val strs = ArrayList<Any>(); val syms = ArrayList<Any>()
        for (k in all) when {
            k is String && JS.arrayIndex(k) >= 0 -> ints.add(k)
            k is String -> strs.add(k)
            else -> syms.add(k)
        }
        if (ints.size > 1) ints.sortBy { it.toLong() }
        val out = ArrayList<Any>(all.size)
        out.addAll(ints); out.addAll(strs); out.addAll(syms)
        return out
    }

    open fun getProto(): JSObject? = proto
    open fun setProto(p: JSObject?): Boolean {
        if (p === proto) return true
        if (!extensible) return false
        var q = p
        while (q != null) { if (q === this) return false; if (q is JSProxy) break; q = q.proto }
        proto = p; return true
    }
    open fun preventExtensions(): Boolean { extensible = false; return true }
    open fun isExtensible(): Boolean = extensible

    // ------------------------------------------------------------------ helpers
    fun get(key: String): Any? = get(key, this)
    fun put(key: Any, v: Any?): Boolean = set(key, v, this)
    /** Define a data property (non-enumerable by default flags). */
    fun defineData(key: Any, v: Any?, flags: Int = PWC) { val p = ownProp(key); if (p != null && getOwnProperty(key) === p) { p.value = v; p.flags = flags; p.getter = null; p.setter = null } else putOwn(key, Prop(v, flags)) }
    fun defineAccessor(key: Any, g: Any?, s: Any?, flags: Int = PC) { putOwn(key, Prop.accessor(g, s, flags)) }
    fun getOwnData(key: Any): Any? { val p = getOwnProperty(key) ?: return null; return if (p.isAccessor) null else p.value }

    override fun toString(): String = "[object $className]"
}

/** Array exotic object with dense storage. */
class JSArray(proto: JSObject?, initial: Int = 0) : JSObject(proto) {
    @JvmField var dense: ArrayList<Any?> = ArrayList(initial)
    @JvmField var lengthWritable = true
    /** When non-null the array has left dense mode and uses props for elements. */
    @JvmField var sparseLength: Long = -1
    override val className get() = "Array"

    val length: Long get() = if (sparseLength >= 0) sparseLength else dense.size.toLong()

    private fun lengthProp() = Prop(length.toDouble(), if (lengthWritable) PW else 0)

    override fun getOwnProperty(key: Any): Prop? {
        if (key == "length") return lengthProp()
        if (sparseLength < 0) {
            val i = JS.arrayIndex(key)
            if (i >= 0) {
                if (i < dense.size) { val v = dense[i]; if (v !== Hole) return Prop(v, PWEC) }
                return null
            }
        }
        return ownProp(key)
    }

    /** Fast element access (no prototype lookup for present elements). */
    fun getIndex(i: Int): Any? {
        if (sparseLength < 0 && i >= 0 && i < dense.size) { val v = dense[i]; if (v !== Hole) return v }
        return get(i.toString(), this)
    }
    fun setIndex(i: Int, v: Any?): Boolean {
        if (sparseLength < 0 && i >= 0 && extensible) {
            if (i < dense.size) { if (dense[i] !== Hole || !protoHasIndexSetter()) { dense[i] = v; return true } }
            else if (i == dense.size && lengthWritable) { dense.add(v); return true }
        }
        return set(i.toString(), v, this)
    }
    private fun protoHasIndexSetter() = false

    override fun defineOwnProperty(key: Any, d: Desc, throwOnFail: Boolean): Boolean {
        if (key == "length") {
            if (d.value != null) {
                val newLen = JS.toNumber(d.value)
                val u = JS.toUint32(d.value)
                if (u.toDouble() != newLen) throw Realm.current().rangeError("Invalid array length")
                if (!lengthWritable && u != length) return fail(throwOnFail, "Cannot assign to read only property 'length'")
                setLength(u)
            }
            if (d.writable == false) lengthWritable = false
            return true
        }
        val i = JS.arrayIndex(key)
        if (i >= 0 && sparseLength < 0) {
            val simple = (d.isAccessor.not()) && (d.writable ?: true) && (d.enumerable ?: true) && (d.configurable ?: true)
            val existing = if (i < dense.size) dense[i] else Hole
            if (simple && (existing !== Hole || d.writable == true && d.enumerable == true && d.configurable == true || d.value != null && existing === Hole && d.writable == true)) {
                if (!extensible && existing === Hole) return fail(throwOnFail, "Cannot add property $i, object is not extensible")
                if (i < dense.size) { dense[i] = d.value ?: (if (existing === Hole) Undefined else existing); return true }
                if (i - dense.size < 4096) {
                    if (!lengthWritable) return fail(throwOnFail, "Cannot add property $i")
                    while (dense.size < i) dense.add(Hole)
                    dense.add(d.value ?: Undefined); return true
                }
            }
            makeSparse()
        }
        if (i >= 0) {
            if (i >= length && !lengthWritable) return fail(throwOnFail, "Cannot add property $i")
            val ok = super.defineOwnProperty(key, d, throwOnFail)
            if (ok && i >= sparseLength) sparseLength = i.toLong() + 1
            return ok
        }
        return super.defineOwnProperty(key, d, throwOnFail)
    }

    override fun set(key: Any, value: Any?, receiver: Any?): Boolean {
        if (receiver === this && key == "length") return defineOwnProperty("length", Desc(value = value))
        if (receiver === this && sparseLength < 0) {
            val i = JS.arrayIndex(key)
            if (i >= 0 && i < dense.size && dense[i] !== Hole) { dense[i] = value; return true }
            if (i == dense.size && extensible && lengthWritable && !protoChainHasIndex(key)) { dense.add(value); return true }
        }
        return super.set(key, value, receiver)
    }
    private fun protoChainHasIndex(key: Any): Boolean { var p = proto; while (p != null) { if (p is JSProxy || p.getOwnProperty(key) != null) return true; p = p.proto }; return false }

    override fun delete(key: Any): Boolean {
        if (key == "length") return false
        if (sparseLength < 0) {
            val i = JS.arrayIndex(key)
            if (i >= 0) { if (i < dense.size) { if (i == dense.size - 1 && false) dense.removeAt(i) else dense[i] = Hole }; return true }
        }
        return super.delete(key)
    }

    fun setLength(n: Long) {
        if (sparseLength < 0) {
            if (n <= dense.size) { while (dense.size > n) dense.removeAt(dense.size - 1); return }
            if (n - dense.size < 100000) { while (dense.size < n) dense.add(Hole); return }
            makeSparse()
        }
        if (n < sparseLength) {
            val rm = propKeys().filter { val i = JS.arrayIndex(it); i >= 0 && i >= n }
            for (k in rm) removeProp(k)
        }
        sparseLength = n
    }

    private fun makeSparse() {
        if (sparseLength >= 0) return
        val old = propKeys().map { it to ownProp(it)!! }; clearProps()
        for ((i, v) in dense.withIndex()) if (v !== Hole) putProp(i.toString(), Prop(v, PWEC))
        for ((k, p) in old) putProp(k, p)
        sparseLength = dense.size.toLong()
        dense = ArrayList()
    }

    override fun ownKeys(): List<Any> {
        if (sparseLength >= 0) { val k = super.ownKeys().toMutableList(); k.add(k.indexOfFirst { JS.arrayIndex(it) < 0 }.let { if (it < 0) k.size else it }, "length"); return k }
        val out = ArrayList<Any>(dense.size + propCount + 1)
        for (i in dense.indices) if (dense[i] !== Hole) out.add(i.toString())
        out.add("length")
        out.addAll(super.ownKeys())
        return out
    }

    override fun preventExtensions(): Boolean { extensible = false; return true }

}

abstract class JSFunctionBase(proto: JSObject?) : JSObject(proto) {
    override val className get() = "Function"
    override val isCallable get() = true
    abstract fun call(thisArg: Any?, args: Array<Any?>): Any?
    open fun construct(args: Array<Any?>, newTarget: JSObject): Any? = throw Realm.current().typeError("${debugName()} is not a constructor")
    open fun debugName(): String = (getOwnData("name") as? String)?.ifEmpty { "anonymous" } ?: "anonymous"
    var realm: Realm? = null
}

typealias NativeImpl = (thisArg: Any?, args: Array<Any?>, newTarget: JSObject?) -> Any?

class NativeFunction(proto: JSObject?, name: String, length: Int, val ctor: Boolean = false, val impl: NativeImpl) : JSFunctionBase(proto) {
    init { defineData("length", length.toDouble(), PC); defineData("name", name, PC) }
    override val isConstructor get() = ctor
    override fun call(thisArg: Any?, args: Array<Any?>): Any? {
        if (!OP_PROFILE) return impl(thisArg, args, null)
        val t0 = System.nanoTime()
        try { return impl(thisArg, args, null) } finally { OpProfile.nativeNanos.merge(debugName(), System.nanoTime() - t0, Long::plus) }
    }
    override fun construct(args: Array<Any?>, newTarget: JSObject): Any? {
        if (!ctor) return super.construct(args, newTarget)
        return impl(Undefined, args, newTarget)
    }
}

class BoundFunction(proto: JSObject?, val target: JSObject, val boundThis: Any?, val boundArgs: Array<Any?>) : JSFunctionBase(proto) {
    override val isConstructor get() = target.isConstructor
    override fun call(thisArg: Any?, args: Array<Any?>): Any? = Realm.current().call(target, boundThis, arrayOf<Any?>(*boundArgs, *args))
    override fun construct(args: Array<Any?>, newTarget: JSObject): Any? = Realm.current().construct(target, arrayOf<Any?>(*boundArgs, *args), if (newTarget === this) target else newTarget)
}

/** Wrapper objects for primitives (Number, String, Boolean, Symbol, BigInt). */
class JSBoxed(proto: JSObject?, val value: Any?) : JSObject(proto) {
    override val className get() = when (value) { is String -> "String"; is Double -> "Number"; is Boolean -> "Boolean"; is JSSymbol -> "Symbol"; else -> "BigInt" }
    override fun getOwnProperty(key: Any): Prop? {
        if (value is String) {
            if (key == "length") return Prop(value.length.toDouble(), 0)
            val i = JS.arrayIndex(key)
            if (i >= 0 && i < value.length) return Prop(value[i].toString(), PE)
        }
        return super.getOwnProperty(key)
    }
    override fun defineOwnProperty(key: Any, d: Desc, throwOnFail: Boolean): Boolean {
        if (value is String && (key == "length" || JS.arrayIndex(key).let { it >= 0 && it < value.length })) return fail(throwOnFail, "Cannot redefine property: $key")
        return super.defineOwnProperty(key, d, throwOnFail)
    }
    override fun ownKeys(): List<Any> {
        if (value !is String) return super.ownKeys()
        val out = ArrayList<Any>()
        for (i in value.indices) out.add(i.toString())
        val rest = super.ownKeys()
        out.addAll(rest.filter { JS.arrayIndex(it) >= 0 })
        out.add("length")
        out.addAll(rest.filter { JS.arrayIndex(it) < 0 })
        return out
    }
}

/** Error instances carry a [[ErrorData]] slot. */
class JSError(proto: JSObject?) : JSObject(proto) {
    override val className get() = "Error"
    /** Where it was created (innermost first), for error reports and `stack`. */
    var trace: List<StackLine> = emptyList()
}

/** Arguments exotic object (unmapped). */
class JSArguments(proto: JSObject?) : JSObject(proto) { override val className get() = "Arguments" }
