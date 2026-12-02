package app.palladium.engine.js

const val PW = 1
const val PE = 2
const val PC = 4
const val PWEC = 7
const val PWC = 5

/**
 * The getter and setter of an accessor property: what a shape-mode object keeps in the slot of an accessor name (the shape's flags say it is
 * one), so a data property costs one reference and an accessor one small object. Treated as immutable: changing an accessor stores a new one.
 */
class Accessor(@JvmField val get: Any?, @JvmField val set: Any?)

/** Marks "no such own property" where null or Undefined would be a possible answer ([JSObject.ownSlot], [JSObject.rawSlot]). */
object Absent

private val EMPTY_ACCESSOR = Accessor(Undefined, Undefined)

/**
 * A property as a descriptor: value or accessor pair plus attribute bits. This is what `getOwnProperty` hands out and what dictionary-mode
 * objects and private elements store; an object in shape mode keeps only the value in a slot and the bits in its shape, so for it a Prop
 * is a snapshot made on demand: changing one changes nothing in the object (use `defineOwnProperty`, `writeOwn`, `setOwnFlags`).
 */
class Prop(@JvmField var value: Any?, @JvmField var flags: Int) {
    @JvmField var acc: Accessor? = null
    var getter: Any?
        get() = acc?.get
        set(v) { val a = acc; acc = if (a != null) { if (v == null && a.set == null) null else Accessor(v, a.set) } else if (v != null) Accessor(v, null) else null }
    var setter: Any?
        get() = acc?.set
        set(v) { val a = acc; acc = if (a != null) { if (v == null && a.get == null) null else Accessor(a.get, v) } else if (v != null) Accessor(null, v) else null }
    val isAccessor get() = acc != null || (flags and 8) != 0
    val writable get() = flags and PW != 0
    val enumerable get() = flags and PE != 0
    val configurable get() = flags and PC != 0
    companion object {
        fun accessor(g: Any?, s: Any?, flags: Int) = Prop(Undefined, flags or 8).also { it.acc = Accessor(g ?: Undefined, s ?: Undefined) }
        /** The Prop for a slot's content: [v] is the value, or an [Accessor] when [flags] has the accessor bit. */
        fun of(v: Any?, flags: Int): Prop = if (flags and 8 != 0) Prop(Undefined, flags).also { it.acc = v as Accessor } else Prop(v, flags)
    }
}

/** Property descriptor for defineProperty: null fields are absent. */
class Desc(var value: Any? = null, var get: Any? = null, var set: Any? = null, var writable: Boolean? = null, var enumerable: Boolean? = null, var configurable: Boolean? = null) {
    val isAccessor get() = get != null || set != null
    val isData get() = value != null || writable != null
}

private val NO_SLOTS = arrayOfNulls<Any?>(0)

/** What a slot (or a snapshot Prop) holds: the value, or the [Accessor] of an accessor property; [Absent] for null. */
internal fun slotOf(p: Prop?): Any? = if (p == null) Absent else if (p.flags and 8 != 0 || p.acc != null) (p.acc ?: EMPTY_ACCESSOR) else p.value

open class JSObject(@JvmField var proto: JSObject?) {
    /**
     * Where the named properties are: for a shape ([Shape]) `slots[shape.indexOf(key)]` holds the value (an [Accessor] for an accessor) and
     * `shape.flags` the attributes; in dictionary mode (shape [Shape.DICT]) `dict` holds a [Prop] per name. Use the methods below, not these.
     */
    @JvmField var shape: Shape = Shape.EMPTY
    @JvmField var slots: Array<Any?> = NO_SLOTS
    @JvmField var dict: LinkedHashMap<Any, Prop>? = null
    @JvmField var extensible = true
    /**
     * True for objects whose own properties are not only what is stored (they override `getOwnProperty`/`defineOwnProperty`: arrays, string
     * wrappers, proxies, typed arrays, module namespaces, DOM wrappers). Base-class code then asks `getOwnProperty` instead of reading storage.
     */
    @JvmField var exotic = false
    open val className: String get() = "Object"
    open val isCallable: Boolean get() = false
    open val isConstructor: Boolean get() = false
    /** Host data slot (DOM node wrappers, internal state). */
    @JvmField var host: Any? = null
    /** Private class elements. */
    var privates: HashMap<PrivateKey, Prop>? = null

    constructor(proto: JSObject?, shape: Shape) : this(proto) { this.shape = shape }

    // ------------------------------------------------------------------ named property storage (raw: ignores what exotic subclasses add)
    /** The raw content of [key]'s slot (the value, or an [Accessor]), or [Absent]. */
    fun rawSlot(key: Any): Any? {
        val d = dict
        if (d != null) { val p = d[key] ?: return Absent; return if (p.flags and 8 != 0) (p.acc ?: EMPTY_ACCESSOR) else p.value }
        val i = shape.indexOf(key)
        return if (i >= 0) slots[i] else Absent
    }
    /** The attribute bits of [key] in raw storage, or -1. */
    fun rawFlags(key: Any): Int {
        val d = dict
        if (d != null) { val p = d[key] ?: return -1; return p.flags and 15 }
        val sh = shape
        val i = sh.indexOf(key)
        return if (i >= 0) sh.flags[i].toInt() else -1
    }
    /** Like [rawSlot] but through `getOwnProperty` for exotic objects. */
    fun ownSlot(key: Any): Any? = if (exotic) slotOf(getOwnProperty(key)) else rawSlot(key)
    /** [key] as a Prop: live in dictionary mode, a snapshot in shape mode. */
    fun ownProp(key: Any): Prop? {
        val d = dict
        if (d != null) return d[key]
        val sh = shape
        val i = sh.indexOf(key)
        return if (i >= 0) Prop.of(slots[i], sh.flags[i].toInt()) else null
    }
    /** Whether [key] is an own property (exotic objects included). */
    fun hasOwn(key: Any): Boolean = if (exotic) getOwnProperty(key) != null else rawFlags(key) >= 0
    /** The attribute bits of own property [key] (exotic objects included), or -1. */
    fun ownFlags(key: Any): Int { if (!exotic) return rawFlags(key); val p = getOwnProperty(key) ?: return -1; return p.flags and 15 }

    /** Whether [key] is an own enumerable property (exotic objects included). */
    fun isEnumerableOwn(key: Any): Boolean { val f = ownFlags(key); return f >= 0 && f and PE != 0 }

    /** Stores [v] (an [Accessor] when [flags] has the accessor bit) as [key]: adds the name, or replaces value and attributes. */
    fun putRaw(key: Any, v: Any?, flags: Int) {
        val d = dict
        if (d != null) {
            val p = d[key]
            if (p == null) d[key] = Prop.of(v, flags)
            else if (flags and 8 != 0) { p.value = Undefined; p.acc = v as Accessor; p.flags = flags } else { p.value = v; p.acc = null; p.flags = flags }
            return
        }
        val sh = shape
        val i = sh.indexOf(key)
        if (i < 0) { addRaw(key, v, flags); return }
        if (sh.flags[i].toInt() == flags) { slots[i] = v; return }
        val ns = if (Shape.ENABLED && sh.count <= REFLAG_ONE) sh.withFlags(i, flags) else null
        if (ns != null) { shape = ns; slots[i] = v } else { toDict(); putRaw(key, v, flags) }
    }
    fun putProp(key: Any, p: Prop) { putRaw(key, slotOf(p), p.flags and 15) }
    /** Overwrites the value of own writable data property [key] that exists in raw storage. */
    fun writeOwn(key: Any, v: Any?) {
        val d = dict
        if (d != null) { d[key]!!.value = v; return }
        slots[shape.indexOf(key)] = v
    }
    /** Replaces the attribute bits of the own property [key] (which must exist in raw storage) and keeps its content. */
    fun setOwnFlags(key: Any, flags: Int) { putRaw(key, rawSlot(key), flags) }
    private fun addRaw(key: Any, v: Any?, flags: Int) {
        var s = shape
        if (s === Shape.EMPTY && Shape.ENABLED) s = Realm.currentOrNull()?.emptyShape ?: s
        val next = if (Shape.ENABLED && s !== Shape.EMPTY && !isIndexLike(key)) s.add(key, flags) else null
        if (next == null) { toDict(); dict!![key] = Prop.of(v, flags); return }
        val n = s.count
        if (n == slots.size) slots = slots.copyOf(if (n < 4) 4 else n * 2)
        slots[n] = v; shape = next
    }
    private fun isIndexLike(key: Any) = Shape.isIndexName(key)
    /** Leaves shape mode for good (deletes, index-like names, too many names, exotic objects). */
    fun toDict() {
        if (dict != null) return
        val s = shape
        val m = LinkedHashMap<Any, Prop>(if (s.count < 6) 8 else s.count * 2)
        for (i in 0 until s.count) m[s.keys[i]!!] = Prop.of(slots[i], s.flags[i].toInt())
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
    /**
     * Replaces the attribute bits of every own property at once: [change] maps a name's bits to its new bits (freeze and seal). One shape move
     * for the whole object in shape mode; an object with too many names becomes a dictionary.
     */
    fun reflagAll(change: (Int) -> Int) {
        val d = dict
        if (d != null) { for (p in d.values) p.flags = change(p.flags); return }
        val sh = shape
        val n = sh.count
        if (n == 0) return
        val nf = ByteArray(n); var changed = false
        for (i in 0 until n) { val o = sh.flags[i].toInt(); val c = change(o); nf[i] = c.toByte(); if (c != o) changed = true }
        if (!changed) return
        val ns = if (Shape.ENABLED) sh.reflag(nf) else null
        if (ns != null) { shape = ns; return }
        toDict(); reflagAll(change)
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
            if (d.isAccessor) putOwn(key, Accessor(d.get ?: Undefined, d.set ?: Undefined), (flags and PW.inv()) or 8)
            else putOwn(key, d.value ?: Undefined, flags)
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
        var flags = cur.flags and 15
        var value = cur.value
        var acc: Accessor? = cur.acc
        if (d.isAccessor && !cur.isAccessor) { flags = (flags and (PE or PC)) or 8; value = Undefined; acc = EMPTY_ACCESSOR }
        else if (d.isData && cur.isAccessor) { flags = flags and (PE or PC); acc = null; value = Undefined }
        d.value?.let { value = it }
        if (acc != null && (d.get != null || d.set != null)) acc = Accessor(d.get ?: acc.get, d.set ?: acc.set)
        d.writable?.let { flags = if (it) flags or PW else flags and PW.inv() }
        d.enumerable?.let { flags = if (it) flags or PE else flags and PE.inv() }
        d.configurable?.let { flags = if (it) flags or PC else flags and PC.inv() }
        putOwn(key, if (flags and 8 != 0) (acc ?: EMPTY_ACCESSOR) else value, flags)
        return true
    }
    /** Stores a defined property (see [putRaw]); the hook for subclasses that keep some names elsewhere. */
    protected open fun putOwn(key: Any, v: Any?, flags: Int) { putRaw(key, v, flags) }

    protected fun fail(t: Boolean, msg: String): Boolean { if (t) throw Realm.current().typeError(msg); return false }
    fun keyStr(k: Any) = if (k is JSSymbol) k.toString() else k.toString()

    open fun hasProperty(key: Any): Boolean {
        var o: JSObject? = this
        while (o != null) { if (o is JSProxy) return o.hasProperty(key); if (o.hasOwn(key)) return true; o = o.getProto() }
        return false
    }

    open fun get(key: Any, receiver: Any?): Any? {
        var o: JSObject? = this
        while (o != null) {
            if (o is JSProxy && o !== this) return o.get(key, receiver)
            val v = if (o.exotic) slotOf(o.getOwnProperty(key)) else o.rawSlot(key)
            if (v !== Absent) {
                if (v !is Accessor) return v
                val g = v.get
                return if (g is JSObject && g.isCallable) Realm.current().call(g, receiver, NO_ARGS) else Undefined
            }
            o = o.getProto()
        }
        JsDebug.undefinedRead?.let { if (key is String) it(this, key) }
        return Undefined
    }

    open fun set(key: Any, value: Any?, receiver: Any?): Boolean {
        // fast path: own writable data property on receiver itself
        if (receiver === this) {
            if (!exotic) {
                val d = dict
                if (d != null) {
                    val p = d[key]
                    if (p != null && p.flags and 8 == 0) { if (p.flags and PW == 0) return false; p.value = value; return true }
                } else {
                    val sh = shape; val i = sh.indexOf(key)
                    if (i >= 0) { val f = sh.flags[i].toInt(); if (f and 8 == 0) { if (f and PW == 0) return false; slots[i] = value; return true } }
                }
            } else {
                val own = getOwnProperty(key)
                if (own != null && !own.isAccessor) {
                    if (!own.writable) return false
                    if (rawFlags(key) >= 0) writeOwn(key, value) else own.value = value   // a name that is not stored (an element, length) is the subclass's business
                    return true
                }
            }
        }
        var o: JSObject? = this
        while (o != null) {
            if (o is JSProxy) return o.set(key, value, receiver)
            if (o.exotic) {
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
            } else {
                val f = o.rawFlags(key)
                if (f >= 0) {
                    if (f and 8 != 0) {
                        val s = (o.rawSlot(key) as Accessor).set
                        if (s is JSObject && s.isCallable) { Realm.current().call(s, receiver, arrayOf(value)); return true }
                        return false
                    }
                    if (f and PW == 0) return false
                    break
                }
            }
            o = o.getProto()
        }
        if (receiver !is JSObject) return false
        if (!receiver.exotic) {
            val f = receiver.rawFlags(key)
            if (f < 0) {
                if (!receiver.extensible) return false
                receiver.putOwn(key, value, PWEC); return true
            }
            if (f and 8 != 0 || f and PW == 0) return false
            receiver.writeOwn(key, value); return true
        }
        val ex = receiver.getOwnProperty(key)
        if (ex != null) {
            if (ex.isAccessor || !ex.writable) return false
            return receiver.defineOwnProperty(key, Desc(value = value))
        }
        return receiver.defineOwnProperty(key, Desc(value, writable = true, enumerable = true, configurable = true))
    }

    open fun delete(key: Any): Boolean {
        val f = ownFlags(key)
        if (f < 0) return true
        if (f and PC == 0) return false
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
    /** Define a data property (non-enumerable by default flags): raw, replaces whatever is there. */
    fun defineData(key: Any, v: Any?, flags: Int = PWC) { putOwn(key, v, flags and 7) }
    fun defineAccessor(key: Any, g: Any?, s: Any?, flags: Int = PC) { putOwn(key, Accessor(g ?: Undefined, s ?: Undefined), (flags and PW.inv() and 7) or 8) }
    fun getOwnData(key: Any): Any? { val v = ownSlot(key); return if (v === Absent || v is Accessor) null else v }

    override fun toString(): String = "[object $className]"

    companion object {
        /** Most names an object may have for a single attribute change to stay in shape mode (a replay from the root per change). */
        const val REFLAG_ONE = 48
    }
}

/** Array exotic object with dense storage. */
class JSArray(proto: JSObject?, initial: Int = 0) : JSObject(proto) {
    @JvmField var dense: ArrayList<Any?> = ArrayList(initial)
    @JvmField var lengthWritable = true
    /** When non-null the array has left dense mode and uses props for elements. */
    @JvmField var sparseLength: Long = -1
    override val className get() = "Array"
    init { exotic = true }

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
        val old = propKeys().map { Triple(it, rawSlot(it), rawFlags(it)) }; clearProps()
        for ((i, v) in dense.withIndex()) if (v !== Hole) putRaw(i.toString(), v, PWEC)
        for ((k, v, f) in old) putRaw(k, v, f)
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
        if (!OP_PROFILE) { val h = JsDebug.nativeCall; if (h == null) return impl(thisArg, args, null); val r = impl(thisArg, args, null); h(this, thisArg, r, args); return r }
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
    init { exotic = true }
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
