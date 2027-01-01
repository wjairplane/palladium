package app.palladium.engine.js

import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder

class JSArrayBuffer(proto: JSObject?, data0: ByteArray) : JSObject(proto) {
    var data: ByteArray = data0
        set(v) { field = v; bb = ByteBuffer.wrap(v).order(ByteOrder.LITTLE_ENDIAN) }
    var bb: ByteBuffer = ByteBuffer.wrap(data0).order(ByteOrder.LITTLE_ENDIAN)
        private set
    var detached = false
    /** >= 0: a resizable buffer that can grow up to this many bytes. */
    @JvmField var maxByteLength = -1
    override val className get() = "ArrayBuffer"
}

enum class TAKind(val jsName: String, val size: Int, val isBig: Boolean = false) {
    Int8("Int8Array", 1), Uint8("Uint8Array", 1), Uint8Clamped("Uint8ClampedArray", 1),
    Int16("Int16Array", 2), Uint16("Uint16Array", 2), Int32("Int32Array", 4), Uint32("Uint32Array", 4), Float16("Float16Array", 2),
    Float32("Float32Array", 4), Float64("Float64Array", 8),
    BigInt64("BigInt64Array", 8, true), BigUint64("BigUint64Array", 8, true)
}

class JSTypedArray(proto: JSObject?, val kind: TAKind, val buffer: JSArrayBuffer, val byteOffset: Int, private val fixedLength: Int, val lengthTracking: Boolean = false) : JSObject(proto), TypedArrayLike {
    init { exotic = true; toDict() }   // own-property lookups are overridden: never shape-cached, base-class code asks getOwnProperty
    override val className get() = kind.jsName
    val length: Int get() {
        if (buffer.maxByteLength < 0) return if (buffer.detached) 0 else fixedLength
        val bl = buffer.data.size
        if (buffer.detached) return 0
        if (lengthTracking) return if (byteOffset > bl) 0 else (bl - byteOffset) / kind.size
        return if (byteOffset + fixedLength * kind.size > bl) 0 else fixedLength
    }
    /** Detached, or a view on a resizable buffer that no longer covers it. */
    val outOfBounds: Boolean get() {
        if (buffer.detached) return true
        if (buffer.maxByteLength < 0) return false
        val bl = buffer.data.size
        return if (lengthTracking) byteOffset > bl else byteOffset + fixedLength * kind.size > bl
    }

    /** Canonical numeric index: >= 0 valid-looking index, -2 canonical numeric but not an index, -1 not numeric. */
    private fun canon(key: Any): Int {
        if (key !is String || key.isEmpty()) return -1
        val i = JS.arrayIndex(key)
        if (i >= 0) return i
        val c = key[0]
        if (c != '-' && c != 'I' && c != 'N' && (c < '0' || c > '9')) return -1
        if (key == "-0") return -2
        val n = JS.toNumber(key)
        return if (JSNumber.toString(n) == key) -2 else -1
    }

    fun read(i: Int): Any? {
        val bb = buffer.bb; val p = byteOffset + i * kind.size
        return when (kind) {
            TAKind.Int8 -> Dbl.of(bb.get(p).toInt())
            TAKind.Uint8, TAKind.Uint8Clamped -> Dbl.of(bb.get(p).toInt() and 0xFF)
            TAKind.Int16 -> bb.getShort(p).toDouble()
            TAKind.Uint16 -> (bb.getShort(p).toInt() and 0xFFFF).toDouble()
            TAKind.Int32 -> bb.getInt(p).toDouble()
            TAKind.Uint32 -> (bb.getInt(p).toLong() and 0xFFFFFFFFL).toDouble()
            TAKind.Float16 -> Half.toDouble(bb.getShort(p).toInt() and 0xFFFF)
            TAKind.Float32 -> bb.getFloat(p).toDouble()
            TAKind.Float64 -> bb.getDouble(p)
            TAKind.BigInt64 -> BigInteger.valueOf(bb.getLong(p))
            TAKind.BigUint64 -> { val l = bb.getLong(p); if (l >= 0) BigInteger.valueOf(l) else BigInteger.valueOf(l).add(BigInteger.ONE.shiftLeft(64)) }
        }
    }
    /** [v] must already be a Double (or BigInteger for the BigInt kinds). */
    fun write(i: Int, v: Any?) {
        val bb = buffer.bb; val p = byteOffset + i * kind.size
        when (kind) {
            TAKind.Int8, TAKind.Uint8 -> bb.put(p, JS.toInt32(v as Double).toByte())
            TAKind.Uint8Clamped -> { val d = v as Double; bb.put(p, (if (d.isNaN()) 0 else Math.rint(d.coerceIn(0.0, 255.0)).toInt()).toByte()) }
            TAKind.Int16, TAKind.Uint16 -> bb.putShort(p, JS.toInt32(v as Double).toShort())
            TAKind.Int32, TAKind.Uint32 -> bb.putInt(p, JS.toInt32(v as Double))
            TAKind.Float16 -> bb.putShort(p, Half.fromDouble(v as Double).toShort())
            TAKind.Float32 -> bb.putFloat(p, (v as Double).toFloat())
            TAKind.Float64 -> bb.putDouble(p, v as Double)
            TAKind.BigInt64, TAKind.BigUint64 -> bb.putLong(p, (v as BigInteger).toLong())
        }
    }
    fun coerce(v: Any?): Any? = if (kind.isBig) NumberBuiltins.toBigInt(Realm.current(), v) else JS.toNumber(v)

    override fun getIndexed(i: Int): Any? = if (i >= 0 && i < length) read(i) else Undefined
    override fun setIndexed(i: Int, v: Any?) { val c = coerce(v); if (i >= 0 && i < length) write(i, c) }

    override fun getOwnProperty(key: Any): Prop? {
        val i = canon(key)
        if (i == -1) return super.getOwnProperty(key)
        return if (i >= 0 && i < length) Prop(read(i), PWEC) else null
    }
    override fun hasProperty(key: Any): Boolean {
        val i = canon(key)
        if (i == -1) return super.hasProperty(key)
        return i >= 0 && i < length
    }
    override fun defineOwnProperty(key: Any, d: Desc, throwOnFail: Boolean): Boolean {
        val i = canon(key)
        if (i == -1) return super.defineOwnProperty(key, d, throwOnFail)
        if (i < 0 || i >= length) return fail(throwOnFail, "Invalid typed array index")
        if (d.configurable == false || d.enumerable == false || d.isAccessor || d.writable == false) return fail(throwOnFail, "Cannot redefine property: $key")
        d.value?.let { setIndexed(i, it) }
        return true
    }
    override fun get(key: Any, receiver: Any?): Any? {
        val i = canon(key)
        if (i == -1) return super.get(key, receiver)
        return if (i >= 0 && i < length) read(i) else Undefined
    }
    override fun set(key: Any, value: Any?, receiver: Any?): Boolean {
        val i = canon(key)
        if (i == -1) return super.set(key, value, receiver)
        if (receiver === this) { setIndexed(i, value); return true }
        if (i < 0 || i >= length) return true
        return super.set(key, value, receiver)
    }
    override fun delete(key: Any): Boolean {
        val i = canon(key)
        if (i == -1) return super.delete(key)
        return !(i >= 0 && i < length)
    }
    override fun ownKeys(): List<Any> {
        val out = ArrayList<Any>(length + propCount)
        for (i in 0 until length) out.add(i.toString())
        out.addAll(super.ownKeys())
        return out
    }
}

object TypedArrays {
    fun newBuffer(r: Realm, bytes: ByteArray): JSArrayBuffer = JSArrayBuffer(r.global.get("ArrayBuffer").let { (it as JSObject).get("prototype") as JSObject }, bytes)
    fun newUint8Array(r: Realm, bytes: ByteArray): JSTypedArray {
        val c = r.global.get("Uint8Array") as JSObject
        return JSTypedArray(c.get("prototype") as JSObject, TAKind.Uint8, newBuffer(r, bytes), 0, bytes.size)
    }
    /** Bytes viewed by an ArrayBuffer / typed array / DataView, or null. */
    fun bytesOf(v: Any?): ByteArray? = when (v) {
        is JSArrayBuffer -> v.data.copyOf()
        is JSTypedArray -> v.buffer.data.copyOfRange(v.byteOffset, v.byteOffset + v.length * v.kind.size)
        is JSDataView -> v.buffer.data.copyOfRange(v.byteOffset, v.byteOffset + v.byteLength)
        else -> null
    }

    fun install(r: Realm) = with(r) {
        val abProto = JSObject(objectProto)
        val AB = ctor("ArrayBuffer", 1, abProto) { _, a, nt ->
            if (nt == null) throw typeError("Constructor ArrayBuffer requires 'new'")
            val len = JS.toIndex(a.arg(0), "Invalid array buffer length")
            var maxLen = -1L
            val opts = a.arg(1)
            if (opts is JSObject) { val m = opts.get("maxByteLength", opts); if (m !== Undefined) maxLen = JS.toIndex(m, "Invalid array buffer max length") }
            if (maxLen >= 0 && len > maxLen) throw rangeError("Invalid array buffer max length")
            val pr = protoFromCtor(nt, abProto)
            if (len > Int.MAX_VALUE - 8 || maxLen > Int.MAX_VALUE - 8) throw rangeError("Array buffer allocation failed")
            JSArrayBuffer(pr, ByteArray(len.toInt())).also { it.maxByteLength = maxLen.toInt() }
        }
        AB.defineAccessor(symSpecies, native("get [Symbol.species]", 0) { t, _, _ -> t }, Undefined, PC)
        fun thisBuf(t: Any?, m: String) = t as? JSArrayBuffer ?: throw typeError("Method ArrayBuffer.prototype.$m called on incompatible receiver ${objectLabel(t)}")
        method(AB, "isView", 1) { _, a, _ -> a.arg(0) is JSTypedArray || a.arg(0) is JSDataView }
        getter(abProto, "byteLength") { t, _, _ -> thisBuf(t, "byteLength").data.size.toDouble() }
        getter(abProto, "maxByteLength") { t, _, _ -> val b = thisBuf(t, "maxByteLength"); if (b.detached) 0.0 else (if (b.maxByteLength >= 0) b.maxByteLength else b.data.size).toDouble() }
        getter(abProto, "resizable") { t, _, _ -> thisBuf(t, "resizable").maxByteLength >= 0 }
        method(abProto, "resize", 1) { t, a, _ ->
            val b = thisBuf(t, "resize"); if (b.maxByteLength < 0) throw typeError("Method ArrayBuffer.prototype.resize called on incompatible receiver #<ArrayBuffer>")
            val n = JS.toIndex(a.arg(0), "Invalid array buffer length")
            if (b.detached) throw typeError("Cannot perform ArrayBuffer.prototype.resize on a detached ArrayBuffer")
            if (n > b.maxByteLength) throw rangeError("ArrayBuffer.prototype.resize: Invalid length parameter")
            b.data = b.data.copyOf(n.toInt()); Undefined
        }
        getter(abProto, "detached") { t, _, _ -> thisBuf(t, "detached").detached }
        method(abProto, "slice", 2) { t, a, _ ->
            val b = thisBuf(t, "slice"); if (b.detached) throw typeError("Cannot perform ArrayBuffer.prototype.slice on a detached ArrayBuffer")
            val len = b.data.size
            fun rel(v: Any?, def: Int): Int { if (v === Undefined) return def; val d = JS.toIntegerOrInfinity(v); return if (d < 0) maxOf(0.0, len + d).toInt() else minOf(d, len.toDouble()).toInt() }
            val from = rel(a.arg(0), 0); val to = rel(a.arg(1), len)
            JSArrayBuffer(abProto, if (to > from) b.data.copyOfRange(from, to) else ByteArray(0))
        }
        fun transfer(t: Any?, a: Array<Any?>, m: String): Any? {
            val b = thisBuf(t, m); if (b.detached) throw typeError("Cannot perform ArrayBuffer.prototype.$m on a detached ArrayBuffer")
            val n = if (a.arg(0) === Undefined) b.data.size else JS.toIndex(a.arg(0)).toInt()
            if (b.detached) throw typeError("Cannot perform ArrayBuffer.prototype.$m on a detached ArrayBuffer")
            val keep = m == "transfer" && b.maxByteLength >= 0
            if (keep && n > b.maxByteLength) throw rangeError("Invalid array buffer length")
            val nb = JSArrayBuffer(abProto, b.data.copyOf(n))
            if (keep) nb.maxByteLength = b.maxByteLength
            b.data = ByteArray(0); b.detached = true
            return nb
        }
        method(abProto, "transfer", 0) { t, a, _ -> transfer(t, a, "transfer") }
        method(abProto, "transferToFixedLength", 0) { t, a, _ -> transfer(t, a, "transferToFixedLength") }
        abProto.defineData(symToStringTag, "ArrayBuffer", PC)

        // ------------------------------------------------------------ %TypedArray%
        val taProto = JSObject(objectProto)
        val TA = nativeCtor("TypedArray", 0) { _, _, _ -> throw typeError("Abstract class TypedArray not directly constructable") }
        TA.defineData("prototype", taProto, 0); taProto.defineData("constructor", TA, PWC)
        TA.defineAccessor(symSpecies, native("get [Symbol.species]", 0) { t, _, _ -> t }, Undefined, PC)
        val ctors = HashMap<TAKind, JSObject>()
        val protos = HashMap<TAKind, JSObject>()

        fun thisTA(t: Any?): JSTypedArray = t as? JSTypedArray ?: throw typeError("this is not a typed array.")
        fun validTA(t: Any?): JSTypedArray { val ta = thisTA(t); if (ta.outOfBounds) throw typeError("Cannot perform %TypedArray%.prototype method on a detached or out-of-bounds ArrayBuffer"); return ta }

        fun allocate(kind: TAKind, proto: JSObject, len: Int): JSTypedArray {
            if (len.toLong() * kind.size > Int.MAX_VALUE - 8) throw rangeError("Invalid typed array length: $len")
            return JSTypedArray(proto, kind, JSArrayBuffer(abProto, ByteArray(len * kind.size)), 0, len)
        }
        // Both views have been validated and contain the same kind of numeric values (Number or BigInt).
        // Avoid a temporary List and one box per element, especially for multi-megabyte media buffers.
        fun copyElements(src: JSTypedArray, dst: JSTypedArray, offset: Int) {
            val n = src.length
            if (n == 0) return
            val start = dst.byteOffset + offset * dst.kind.size
            val end = src.byteOffset + n * src.kind.size
            if (src.kind == dst.kind) {
                // copyInto handles overlap and preserves floating-point bit patterns.
                src.buffer.data.copyInto(dst.buffer.data, start, src.byteOffset, end)
                return
            }
            // Conversion can change element widths. Snapshot only overlapping source bytes before writing.
            val input = if (src.buffer.data === dst.buffer.data && start < end && src.byteOffset < start + n * dst.kind.size) {
                val tmp = allocate(src.kind, protos.getValue(src.kind), n)
                src.buffer.data.copyInto(tmp.buffer.data, 0, src.byteOffset, end)
                tmp
            } else src
            for (i in 0 until n) dst.write(offset + i, input.read(i))
        }
        fun fromList(kind: TAKind, proto: JSObject, items: List<Any?>): JSTypedArray {
            val ta = allocate(kind, proto, items.size)
            for ((i, v) in items.withIndex()) ta.setIndexed(i, v)
            return ta
        }
        fun speciesCreate(ta: JSTypedArray, args: Array<Any?>): JSTypedArray {
            val def = ctors[ta.kind]!!
            val c = ta.get("constructor", ta)
            val use: JSObject = if (c === Undefined) def else {
                if (c !is JSObject) throw typeError("The .constructor property is not an object")
                val s = c.get(symSpecies, c)
                if (JS.isNullish(s)) def else if (JS.isConstructor(s)) s as JSObject else throw typeError("object.constructor[Symbol.species] is not a constructor")
            }
            val res = construct(use, args) as? JSTypedArray ?: throw typeError("species constructor did not return a TypedArray object")
            if (res.kind.isBig != ta.kind.isBig) throw typeError("Content type mismatch")
            if (args.size == 1 && args[0] is Double && res.length < (args[0] as Double)) throw typeError("species constructor returned a too small TypedArray")
            return res
        }
        fun createFrom(c: Any?, args: Array<Any?>): JSTypedArray {
            if (!JS.isConstructor(c)) throw typeError("${JS.toStringSafe(c)} is not a constructor")
            val res = construct(c as JSObject, args) as? JSTypedArray ?: throw typeError("constructor did not return a TypedArray")
            if (args.size == 1 && args[0] is Double && res.length < (args[0] as Double)) throw typeError("TypedArray too small")
            return res
        }

        fun vals(ta: JSTypedArray): List<Any?> = List(ta.length) { ta.read(it) }
        fun relIdx(v: Any?, len: Int, def: Int): Int { if (v === Undefined) return def; val d = JS.toIntegerOrInfinity(v); return if (d < 0) maxOf(0.0, len + d).toInt() else minOf(d, len.toDouble()).toInt() }

        method(TA, "of", 0) { t, a, _ -> val res = createFrom(t, arrayOf(a.size.toDouble())); for ((i, v) in a.withIndex()) res.setIndexed(i, v); res }
        method(TA, "from", 1) { t, a, _ ->
            val src = a.arg(0); val mapFn = a.arg(1); val thisArg = a.arg(2)
            if (mapFn !== Undefined && !JS.isCallable(mapFn)) throw typeError("${JS.toStringSafe(mapFn)} is not a function")
            val iterM = if (src is JSObject || src is String) vm.getMethod(src, symIterator) else null
            val items: List<Any?> = if (iterM != null) { val l = ArrayList<Any?>(); vm.iterate(src) { l.add(it); true }; l }
                else { val o = JS.toObject(src); val n = lengthOf(o).toInt(); List(n) { o.get(it.toString(), o) } }
            val res = createFrom(t, arrayOf(items.size.toDouble()))
            for ((i, v) in items.withIndex()) res.setIndexed(i, if (mapFn !== Undefined) call(mapFn, thisArg, arrayOf(v, i.toDouble())) else v)
            res
        }

        getter(taProto, "buffer") { t, _, _ -> thisTA(t).buffer }
        getter(taProto, "byteLength") { t, _, _ -> val ta = thisTA(t); (ta.length * ta.kind.size).toDouble() }
        getter(taProto, "byteOffset") { t, _, _ -> val ta = thisTA(t); if (ta.outOfBounds) 0.0 else ta.byteOffset.toDouble() }
        getter(taProto, "length") { t, _, _ -> thisTA(t).length.toDouble() }
        getter(taProto, symToStringTag) { t, _, _ -> (t as? JSTypedArray)?.kind?.jsName ?: Undefined }

        method(taProto, "at", 1) { t, a, _ -> val ta = validTA(t); val k0 = JS.toIntegerOrInfinity(a.arg(0)); val k = if (k0 >= 0) k0 else ta.length + k0; if (k < 0 || k >= ta.length) Undefined else ta.read(k.toInt()) }
        method(taProto, "copyWithin", 2) { t, a, _ ->
            val ta = validTA(t); val len = ta.length
            val to = relIdx(a.arg(0), len, 0); val from = relIdx(a.arg(1), len, 0); val fin = relIdx(a.arg(2), len, len)
            if (ta.buffer.detached) throw typeError("Cannot perform %TypedArray%.prototype.copyWithin on a detached ArrayBuffer")
            val count = minOf(fin - from, len - to, ta.length - from, ta.length - to)
            if (count > 0) { val d = ta.buffer.data; val sz = ta.kind.size; System.arraycopy(d, ta.byteOffset + from * sz, d, ta.byteOffset + to * sz, count * sz) }
            ta
        }
        method(taProto, "entries", 0) { t, _, _ -> JSArrayIterator(arrayIteratorProto, validTA(t), 2) }
        method(taProto, "keys", 0) { t, _, _ -> JSArrayIterator(arrayIteratorProto, validTA(t), 0) }
        val taValues = method(taProto, "values", 0) { t, _, _ -> JSArrayIterator(arrayIteratorProto, validTA(t), 1) }
        taProto.defineData(symIterator, taValues, PWC)
        method(taProto, "every", 1) { t, a, _ -> val ta = validTA(t); val f = fnArg(a.arg(0), "every"); var ok = true; val len0 = ta.length; for (i in 0 until len0) if (!JS.toBoolean(call(f, a.arg(1), arrayOf(ta.getIndexed(i), i.toDouble(), ta)))) { ok = false; break }; ok }
        method(taProto, "some", 1) { t, a, _ -> val ta = validTA(t); val f = fnArg(a.arg(0), "some"); var ok = false; val len0 = ta.length; for (i in 0 until len0) if (JS.toBoolean(call(f, a.arg(1), arrayOf(ta.getIndexed(i), i.toDouble(), ta)))) { ok = true; break }; ok }
        method(taProto, "fill", 1) { t, a, _ ->
            val ta = validTA(t); val v = ta.coerce(a.arg(0)); val len = ta.length
            val s = relIdx(a.arg(1), len, 0); val e = relIdx(a.arg(2), len, len)
            if (ta.outOfBounds) throw typeError("Cannot perform %TypedArray%.prototype.fill on a detached or out-of-bounds ArrayBuffer")
            for (i in s until minOf(e, ta.length)) ta.write(i, v); ta
        }
        method(taProto, "filter", 1) { t, a, _ ->
            val ta = validTA(t); val f = fnArg(a.arg(0), "filter")
            val kept = ArrayList<Any?>(); val len0 = ta.length
            for (i in 0 until len0) { val v = ta.getIndexed(i); if (JS.toBoolean(call(f, a.arg(1), arrayOf(v, i.toDouble(), ta)))) kept.add(v) }
            val res = speciesCreate(ta, arrayOf(kept.size.toDouble())); for ((i, v) in kept.withIndex()) res.setIndexed(i, v); res
        }
        fun findImpl(name: String, fromEnd: Boolean, wantIndex: Boolean) = method(taProto, name, 1) { t, a, _ ->
            val ta = validTA(t); val f = fnArg(a.arg(0), name); val len = ta.length
            var res: Any? = if (wantIndex) -1.0 else Undefined
            val range = if (fromEnd) (len - 1 downTo 0) else (0 until len)
            for (i in range) { val v = ta.getIndexed(i); if (JS.toBoolean(call(f, a.arg(1), arrayOf(v, i.toDouble(), ta)))) { res = if (wantIndex) i.toDouble() else v; break } }
            res
        }
        findImpl("find", false, false); findImpl("findIndex", false, true); findImpl("findLast", true, false); findImpl("findLastIndex", true, true)
        method(taProto, "forEach", 1) { t, a, _ -> val ta = validTA(t); val f = fnArg(a.arg(0), "forEach"); val len0 = ta.length; for (i in 0 until len0) call(f, a.arg(1), arrayOf(ta.getIndexed(i), i.toDouble(), ta)); Undefined }
        method(taProto, "includes", 1) { t, a, _ ->
            val ta = validTA(t); val len = ta.length; if (len == 0) return@method false
            var k = relIdx(a.arg(1), len, 0); var found = false
            while (k < len) { if (JS.sameValueZero(if (k < ta.length) ta.read(k) else Undefined, a.arg(0))) { found = true; break }; k++ }
            found
        }
        method(taProto, "indexOf", 1) { t, a, _ ->
            val ta = validTA(t); val len = ta.length; if (len == 0) return@method -1.0
            var k = relIdx(a.arg(1), len, 0); var res = -1.0
            while (k < minOf(len, ta.length)) { if (JS.strictEquals(ta.read(k), a.arg(0))) { res = k.toDouble(); break }; k++ }
            res
        }
        method(taProto, "lastIndexOf", 1) { t, a, _ ->
            val ta = validTA(t); val len = ta.length; if (len == 0) return@method -1.0
            val n = if (a.size > 1) JS.toIntegerOrInfinity(a[1]) else (len - 1).toDouble()
            var k = if (n >= 0) minOf(n, (len - 1).toDouble()).toInt() else (len + n).toInt()
            var res = -1.0
            while (k >= 0) { if (k < ta.length && JS.strictEquals(ta.read(k), a.arg(0))) { res = k.toDouble(); break }; k-- }
            res
        }
        method(taProto, "join", 1) { t, a, _ ->
            val ta = validTA(t); val len = ta.length; val sep = if (a.arg(0) === Undefined) "," else JS.toString(a.arg(0))
            (0 until len).joinToString(sep) { val v = ta.getIndexed(it); if (v === Undefined) "" else JS.toString(v) }
        }
        method(taProto, "map", 1) { t, a, _ ->
            val ta = validTA(t); val f = fnArg(a.arg(0), "map"); val len = ta.length
            val res = speciesCreate(ta, arrayOf(len.toDouble()))
            for (i in 0 until len) res.setIndexed(i, call(f, a.arg(1), arrayOf(ta.getIndexed(i), i.toDouble(), ta)))
            res
        }
        method(taProto, "reduce", 1) { t, a, _ ->
            val ta = validTA(t); val f = fnArg(a.arg(0), "reduce"); var i = 0; val len0 = ta.length
            var acc: Any?
            if (a.size > 1) acc = a[1] else { if (len0 == 0) throw typeError("Reduce of empty array with no initial value"); acc = ta.read(0); i = 1 }
            while (i < len0) { acc = call(f, Undefined, arrayOf(acc, ta.getIndexed(i), i.toDouble(), ta)); i++ }
            acc
        }
        method(taProto, "reduceRight", 1) { t, a, _ ->
            val ta = validTA(t); val f = fnArg(a.arg(0), "reduceRight"); var i = ta.length - 1
            var acc: Any?
            if (a.size > 1) acc = a[1] else { if (ta.length == 0) throw typeError("Reduce of empty array with no initial value"); acc = ta.read(i); i-- }
            while (i >= 0) { acc = call(f, Undefined, arrayOf(acc, ta.getIndexed(i), i.toDouble(), ta)); i-- }
            acc
        }
        method(taProto, "reverse", 0) { t, _, _ -> val ta = validTA(t); val v = vals(ta).reversed(); for ((i, x) in v.withIndex()) ta.write(i, x); ta }
        method(taProto, "set", 1) { t, a, _ ->
            val ta = thisTA(t); val off = JS.toIntegerOrInfinity(a.arg(1)); if (off < 0) throw rangeError("offset is out of bounds")
            validTA(ta)
            val src = a.arg(0)
            if (src is JSTypedArray) {
                validTA(src)
                if (off + src.length > ta.length) throw rangeError("offset is out of bounds")
                if (src.kind.isBig != ta.kind.isBig) throw typeError("Cannot mix BigInt and other types, use explicit conversions")
                copyElements(src, ta, off.toInt())
            } else {
                val o = JS.toObject(src); val n = lengthOf(o)
                if (off + n > ta.length) throw rangeError("offset is out of bounds")
                for (i in 0 until n.toInt()) ta.setIndexed(off.toInt() + i, o.get(i.toString(), o))
            }
            Undefined
        }
        method(taProto, "slice", 2) { t, a, _ ->
            val ta = validTA(t); val len = ta.length
            val s = relIdx(a.arg(0), len, 0); val e = relIdx(a.arg(1), len, len); val count = maxOf(e - s, 0)
            val res = speciesCreate(ta, arrayOf(count.toDouble()))
            if (count > 0) { if (ta.buffer.detached) throw typeError("Cannot perform %TypedArray%.prototype.slice on a detached ArrayBuffer"); for (i in 0 until minOf(count, ta.length - s)) res.setIndexed(i, ta.read(s + i)) }
            res
        }
        method(taProto, "subarray", 2) { t, a, _ ->
            val ta = thisTA(t); val len = ta.length
            val s = relIdx(a.arg(0), len, 0); val e = relIdx(a.arg(1), len, len); val count = maxOf(e - s, 0)
            val begin = (ta.byteOffset + s * ta.kind.size).toDouble()
            if (ta.lengthTracking && a.arg(1) === Undefined) speciesCreate(ta, arrayOf(ta.buffer, begin))
            else speciesCreate(ta, arrayOf(ta.buffer, begin, count.toDouble()))
        }
        fun sorted(ta: JSTypedArray, cmp: Any?): List<Any?> {
            val items = vals(ta)
            if (cmp === Undefined) return if (ta.kind.isBig) items.sortedWith { x, y -> (x as BigInteger).compareTo(y as BigInteger) } else items.sortedWith { x, y -> (x as Double).compareTo(y as Double) }
            return ArrayBuiltins.sortList(r, items, cmp)
        }
        method(taProto, "sort", 1) { t, a, _ ->
            val cmp = a.arg(0); if (cmp !== Undefined && !JS.isCallable(cmp)) throw typeError("The comparison function must be either a function or undefined")
            val ta = validTA(t); val s = sorted(ta, cmp); for ((i, v) in s.withIndex()) if (i < ta.length) ta.write(i, v); ta
        }
        method(taProto, "toSorted", 1) { t, a, _ ->
            val cmp = a.arg(0); if (cmp !== Undefined && !JS.isCallable(cmp)) throw typeError("The comparison function must be either a function or undefined")
            val ta = validTA(t); fromList(ta.kind, protos[ta.kind]!!, sorted(ta, cmp))
        }
        method(taProto, "toReversed", 0) { t, _, _ -> val ta = validTA(t); fromList(ta.kind, protos[ta.kind]!!, vals(ta).reversed()) }
        method(taProto, "with", 2) { t, a, _ ->
            val ta = validTA(t); val len = ta.length; val rel = JS.toIntegerOrInfinity(a.arg(0)); val idx = if (rel >= 0) rel else len + rel
            val v = ta.coerce(a.arg(1))
            if (idx < 0 || idx >= ta.length) throw rangeError("Invalid typed array index")
            val items = vals(ta).toMutableList(); items[idx.toInt()] = v; fromList(ta.kind, protos[ta.kind]!!, items)
        }
        method(taProto, "toLocaleString", 0) { t, _, _ ->
            val ta = validTA(t)
            (0 until ta.length).joinToString(",") { val v = ta.getIndexed(it); val f = JS.toObject(v).get("toLocaleString"); JS.toString(call(f, v, NO_ARGS)) }
        }
        taProto.defineData("toString", arrayProto.getOwnData("toString"), PWC)

        for (kind in TAKind.entries) {
            val proto = JSObject(taProto)
            protos[kind] = proto
            val C = ctor(kind.jsName, 3, proto) { _, a, nt ->
                if (nt == null) throw typeError("Constructor ${kind.jsName} requires 'new'")
                val pr = protoFromCtor(nt, proto)
                val first = a.arg(0)
                when {
                    first !is JSObject -> {
                        val len = JS.toIndex(first, "Invalid typed array length: ")
                        if (len * kind.size > Int.MAX_VALUE - 8) throw rangeError("Invalid typed array length: $len")
                        allocate(kind, pr, len.toInt())
                    }
                    first is JSArrayBuffer -> {
                        val off = JS.toIndex(a.arg(1))
                        if (off % kind.size != 0L) throw rangeError("start offset of ${kind.jsName} should be a multiple of ${kind.size}")
                        val lenArg = a.arg(2)
                        val newLen = if (lenArg === Undefined) -1L else JS.toIndex(lenArg)
                        if (first.detached) throw typeError("Cannot perform Construct on a detached ArrayBuffer")
                        val bufLen = first.data.size
                        if (newLen < 0 && first.maxByteLength >= 0) {
                            if (off > bufLen) throw rangeError("Start offset $off is outside the bounds of the buffer")
                            return@ctor JSTypedArray(pr, kind, first, off.toInt(), 0, lengthTracking = true)
                        }
                        val count: Long
                        if (newLen < 0) {
                            if (bufLen % kind.size != 0) throw rangeError("byte length of ${kind.jsName} should be a multiple of ${kind.size}")
                            if (off > bufLen) throw rangeError("Start offset $off is outside the bounds of the buffer")
                            count = (bufLen - off) / kind.size
                        } else {
                            count = newLen
                            if (off + count * kind.size > bufLen) throw rangeError("Invalid typed array length: $count")
                        }
                        JSTypedArray(pr, kind, first, off.toInt(), count.toInt())
                    }
                    first is JSTypedArray -> {
                        validTA(first)
                        if (first.kind.isBig != kind.isBig) throw typeError("Cannot mix BigInt and other types, use explicit conversions")
                        allocate(kind, pr, first.length).also { copyElements(first, it, 0) }
                    }
                    else -> {
                        val iterM = vm.getMethod(first, symIterator)
                        val items: List<Any?> = if (iterM != null) {
                            if (first is JSArray && first.sparseLength < 0 && arrayIterIntact()) first.dense.map { if (it === Hole) Undefined else it }
                            else { val l = ArrayList<Any?>(); vm.iterate(first) { l.add(it); true }; l }
                        } else { val n = lengthOf(first).toInt(); List(n) { first.get(it.toString(), first) } }
                        fromList(kind, pr, items)
                    }
                }
            }
            C.setProto(TA)
            ctors[kind] = C
            C.defineData("BYTES_PER_ELEMENT", kind.size.toDouble(), 0)
            proto.defineData("BYTES_PER_ELEMENT", kind.size.toDouble(), 0)
        }

        // ------------------------------------------------------------ Uint8Array base64 / hex (ES2026)
        run {
            val u8 = ctors[TAKind.Uint8]!!; val u8proto = protos[TAKind.Uint8]!!
            val B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
            fun optObj(o: Any?): JSObject? { if (o === Undefined) return null; if (o !is JSObject) throw typeError("options must be an object"); return o }
            fun alphabetOf(o: JSObject?): String { val v = o?.get("alphabet", o) ?: Undefined; if (v === Undefined) return "base64"; if (v !is String || (v != "base64" && v != "base64url")) throw typeError("Invalid alphabet"); return v }
            fun lastChunkOf(o: JSObject?): String { val v = o?.get("lastChunkHandling", o) ?: Undefined; if (v === Undefined) return "loose"; if (v !is String || (v != "loose" && v != "strict" && v != "stop-before-partial")) throw typeError("Invalid lastChunkHandling"); return v }
            class Dec(val read: Int, val bytes: ArrayList<Int>, val error: String?)
            fun isWs(c: Char) = c == ' ' || c == '\t' || c == '\n' || c == '\u000C' || c == '\r'
            fun decodeChunk(chunk: IntArray, n: Int, strict: Boolean, out: ArrayList<Int>): Boolean {
                val c0 = chunk[0]; val c1 = chunk[1]
                if (n == 2) { if (strict && (c1 and 0xF) != 0) return false; out.add(((c0 shl 2) or (c1 shr 4)) and 0xFF); return true }
                val c2 = chunk[2]
                if (n == 3) { if (strict && (c2 and 0x3) != 0) return false; out.add(((c0 shl 2) or (c1 shr 4)) and 0xFF); out.add(((c1 shl 4) or (c2 shr 2)) and 0xFF); return true }
                val c3 = chunk[3]
                out.add(((c0 shl 2) or (c1 shr 4)) and 0xFF); out.add(((c1 shl 4) or (c2 shr 2)) and 0xFF); out.add(((c2 shl 6) or c3) and 0xFF); return true
            }
            fun fromBase64(str: String, alphabet: String, lastChunk: String, maxLength: Int): Dec {
                val out = ArrayList<Int>()
                if (maxLength == 0) return Dec(0, out, null)
                var read = 0; var idx = 0; val chunk = IntArray(4); var cl = 0; val n = str.length
                fun skip(i0: Int): Int { var i = i0; while (i < n && isWs(str[i])) i++; return i }
                while (true) {
                    idx = skip(idx)
                    if (idx == n) {
                        if (cl > 0) {
                            if (lastChunk == "stop-before-partial") return Dec(read, out, null)
                            if (lastChunk == "loose") { if (cl == 1) return Dec(read, out, "bad"); decodeChunk(chunk, cl, false, out) } else return Dec(read, out, "bad")
                        }
                        return Dec(n, out, null)
                    }
                    var ch = str[idx]; idx++
                    if (ch == '=') {
                        if (cl < 2) return Dec(read, out, "bad")
                        idx = skip(idx)
                        if (cl == 2) {
                            if (idx == n) { return if (lastChunk == "stop-before-partial") Dec(read, out, null) else Dec(read, out, "bad") }
                            if (str[idx] == '=') idx = skip(idx + 1)
                        }
                        if (idx < n) return Dec(read, out, "bad")
                        if (!decodeChunk(chunk, cl, lastChunk == "strict", out)) return Dec(read, out, "bad")
                        return Dec(n, out, null)
                    }
                    if (alphabet == "base64url") { if (ch == '+' || ch == '/') return Dec(read, out, "bad"); if (ch == '-') ch = '+' else if (ch == '_') ch = '/' }
                    val v = B64.indexOf(ch); if (v < 0) return Dec(read, out, "bad")
                    val remaining = maxLength - out.size
                    if ((remaining == 1 && cl == 2) || (remaining == 2 && cl == 3)) return Dec(read, out, null)
                    chunk[cl++] = v
                    if (cl == 4) { decodeChunk(chunk, 4, false, out); cl = 0; read = idx; if (out.size == maxLength) return Dec(read, out, null) }
                }
            }
            fun fromHex(str: String, maxLength: Int): Dec {
                val out = ArrayList<Int>(); var read = 0
                if (str.length % 2 != 0) return Dec(0, out, "bad")
                while (read < str.length && out.size < maxLength) {
                    val a = Character.digit(str[read], 16); val b = Character.digit(str[read + 1], 16)
                    if (a < 0 || b < 0 || str[read] > 'f' || str[read + 1] > 'f') return Dec(read, out, "bad")
                    out.add(a * 16 + b); read += 2
                }
                return Dec(read, out, null)
            }
            fun result(bytes: List<Int>, read: Int?): JSTypedArray {
                val ta = allocate(TAKind.Uint8, u8proto, bytes.size); for ((i, b) in bytes.withIndex()) ta.write(i, b.toDouble()); return ta
            }
            method(u8, "fromBase64", 1) { _, a, _ ->
                val str = a.arg(0) as? String ?: throw typeError("Uint8Array.fromBase64 requires a string")
                val o = optObj(a.arg(1)); val alpha = alphabetOf(o); val lc = lastChunkOf(o)
                val d = fromBase64(str, alpha, lc, Int.MAX_VALUE)
                if (d.error != null) throw syntaxError("Invalid base64 string")
                result(d.bytes, null)
            }
            method(u8, "fromHex", 1) { _, a, _ ->
                val str = a.arg(0) as? String ?: throw typeError("Uint8Array.fromHex requires a string")
                val d = fromHex(str, Int.MAX_VALUE)
                if (d.error != null) throw syntaxError("Invalid hex string")
                result(d.bytes, null)
            }
            fun thisU8(t: Any?): JSTypedArray { val ta = t as? JSTypedArray; if (ta == null || ta.kind != TAKind.Uint8) throw typeError("this is not a Uint8Array"); return ta }
            fun setResult(ta: JSTypedArray, d: Dec, what: String): Any? {
                if (ta.outOfBounds) throw typeError("Cannot perform on a detached ArrayBuffer")
                for ((i, b) in d.bytes.withIndex()) ta.write(i, b.toDouble())
                if (d.error != null) throw syntaxError("Invalid $what string")
                val o = JSObject(objectProto); o.defineData("read", d.read.toDouble(), PWEC); o.defineData("written", d.bytes.size.toDouble(), PWEC); return o
            }
            method(u8proto, "setFromBase64", 1) { t, a, _ ->
                val ta = thisU8(t); val str = a.arg(0) as? String ?: throw typeError("setFromBase64 requires a string")
                val o = optObj(a.arg(1)); val alpha = alphabetOf(o); val lc = lastChunkOf(o)
                if (ta.outOfBounds) throw typeError("Cannot perform on a detached ArrayBuffer")
                setResult(ta, fromBase64(str, alpha, lc, ta.length), "base64")
            }
            method(u8proto, "setFromHex", 1) { t, a, _ ->
                val ta = thisU8(t); val str = a.arg(0) as? String ?: throw typeError("setFromHex requires a string")
                if (ta.outOfBounds) throw typeError("Cannot perform on a detached ArrayBuffer")
                setResult(ta, fromHex(str, ta.length), "hex")
            }
            method(u8proto, "toBase64", 0) { t, a, _ ->
                val ta = thisU8(t); val o = optObj(a.arg(0)); val alpha = alphabetOf(o)
                val omit = JS.toBoolean(o?.get("omitPadding", o) ?: Undefined)
                if (ta.outOfBounds) throw typeError("Cannot perform on a detached ArrayBuffer")
                val bytes = ByteArray(ta.length) { (ta.read(it) as Double).toInt().toByte() }
                var enc = java.util.Base64.getEncoder().encodeToString(bytes)
                if (alpha == "base64url") enc = enc.replace('+', '-').replace('/', '_')
                if (omit) enc = enc.trimEnd('=')
                enc
            }
            method(u8proto, "toHex", 0) { t, _, _ ->
                val ta = thisU8(t); if (ta.outOfBounds) throw typeError("Cannot perform on a detached ArrayBuffer")
                val sb = StringBuilder(); for (i in 0 until ta.length) { val b = (ta.read(i) as Double).toInt(); sb.append("0123456789abcdef"[b shr 4]).append("0123456789abcdef"[b and 15]) }
                sb.toString()
            }
        }

        // ------------------------------------------------------------ DataView
        val dvProto = JSObject(objectProto)
        ctor("DataView", 1, dvProto) { _, a, nt ->
            if (nt == null) throw typeError("Constructor DataView requires 'new'")
            val buf = a.arg(0) as? JSArrayBuffer ?: throw typeError("First argument to DataView constructor must be an ArrayBuffer")
            val off = JS.toIndex(a.arg(1))
            if (buf.detached) throw typeError("Cannot perform DataView on a detached ArrayBuffer")
            var bufLen = buf.data.size
            if (off > bufLen) throw rangeError("Start offset $off is outside the bounds of the buffer")
            val lenArg = a.arg(2)
            var tracking = false
            var len = 0L
            if (lenArg === Undefined) { if (buf.maxByteLength >= 0) tracking = true else len = bufLen - off }
            else { len = JS.toIndex(lenArg); if (off + len > bufLen) throw rangeError("Invalid DataView length $len") }
            val pr = protoFromCtor(nt, dvProto)
            if (buf.detached) throw typeError("Cannot perform DataView on a detached ArrayBuffer")
            bufLen = buf.data.size
            if (off > bufLen) throw rangeError("Start offset $off is outside the bounds of the buffer")
            if (!tracking && off + len > bufLen) throw rangeError("Invalid DataView length $len")
            JSDataView(pr, buf, off.toInt(), len.toInt(), tracking)
        }
        fun thisDV(t: Any?) = t as? JSDataView ?: throw typeError("Receiver is not a DataView")
        fun dvCheck(dv: JSDataView, m: String) { if (dv.outOfBounds) throw typeError("Cannot perform DataView.prototype.$m on a detached or out-of-bounds ArrayBuffer") }
        getter(dvProto, "buffer") { t, _, _ -> thisDV(t).buffer }
        getter(dvProto, "byteLength") { t, _, _ -> val dv = thisDV(t); dvCheck(dv, "byteLength"); dv.byteLength.toDouble() }
        getter(dvProto, "byteOffset") { t, _, _ -> val dv = thisDV(t); dvCheck(dv, "byteOffset"); dv.byteOffset.toDouble() }
        dvProto.defineData(symToStringTag, "DataView", PC)
        fun dvAccess(name: String, size: Int, kind: TAKind) {
            method(dvProto, "get$name", 1) { t, a, _ ->
                val dv = thisDV(t); val idx = JS.toIndex(a.arg(0)); val le = JS.toBoolean(a.arg(1))
                dvCheck(dv, "get$name")
                if (idx + size > dv.byteLength) throw rangeError("Offset is outside the bounds of the DataView")
                val bb = ByteBuffer.wrap(dv.buffer.data).order(if (le) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN); val p = dv.byteOffset + idx.toInt()
                when (kind) {
                    TAKind.Int8 -> Dbl.of(bb.get(p).toInt()); TAKind.Uint8 -> Dbl.of(bb.get(p).toInt() and 0xFF)
                    TAKind.Int16 -> bb.getShort(p).toDouble(); TAKind.Uint16 -> (bb.getShort(p).toInt() and 0xFFFF).toDouble()
                    TAKind.Int32 -> bb.getInt(p).toDouble(); TAKind.Uint32 -> (bb.getInt(p).toLong() and 0xFFFFFFFFL).toDouble()
                    TAKind.Float16 -> Half.toDouble(bb.getShort(p).toInt() and 0xFFFF)
                    TAKind.Float32 -> bb.getFloat(p).toDouble(); TAKind.Float64 -> bb.getDouble(p)
                    TAKind.BigInt64 -> BigInteger.valueOf(bb.getLong(p))
                    else -> { val l = bb.getLong(p); if (l >= 0) BigInteger.valueOf(l) else BigInteger.valueOf(l).add(BigInteger.ONE.shiftLeft(64)) }
                }
            }
            method(dvProto, "set$name", 2) { t, a, _ ->
                val dv = thisDV(t); val idx = JS.toIndex(a.arg(0))
                val v: Any? = if (kind.isBig) NumberBuiltins.toBigInt(r, a.arg(1)) else JS.toNumber(a.arg(1))
                val le = JS.toBoolean(a.arg(2))
                dvCheck(dv, "set$name")
                if (idx + size > dv.byteLength) throw rangeError("Offset is outside the bounds of the DataView")
                val bb = ByteBuffer.wrap(dv.buffer.data).order(if (le) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN); val p = dv.byteOffset + idx.toInt()
                when (kind) {
                    TAKind.Int8, TAKind.Uint8 -> bb.put(p, JS.toInt32(v as Double).toByte())
                    TAKind.Int16, TAKind.Uint16 -> bb.putShort(p, JS.toInt32(v as Double).toShort())
                    TAKind.Int32, TAKind.Uint32 -> bb.putInt(p, JS.toInt32(v as Double))
                    TAKind.Float16 -> bb.putShort(p, Half.fromDouble(v as Double).toShort())
                    TAKind.Float32 -> bb.putFloat(p, (v as Double).toFloat()); TAKind.Float64 -> bb.putDouble(p, v as Double)
                    else -> bb.putLong(p, (v as BigInteger).toLong())
                }
                Undefined
            }
        }
        dvAccess("Int8", 1, TAKind.Int8); dvAccess("Uint8", 1, TAKind.Uint8); dvAccess("Int16", 2, TAKind.Int16); dvAccess("Uint16", 2, TAKind.Uint16)
        dvAccess("Int32", 4, TAKind.Int32); dvAccess("Uint32", 4, TAKind.Uint32); dvAccess("Float16", 2, TAKind.Float16); dvAccess("Float32", 4, TAKind.Float32); dvAccess("Float64", 8, TAKind.Float64)
        dvAccess("BigInt64", 8, TAKind.BigInt64); dvAccess("BigUint64", 8, TAKind.BigUint64)
    }
}

class JSDataView(proto: JSObject?, val buffer: JSArrayBuffer, val byteOffset: Int, private val fixedByteLength: Int, val lengthTracking: Boolean = false) : JSObject(proto) {
    override val className get() = "DataView"
    val byteLength: Int get() = if (lengthTracking) maxOf(0, buffer.data.size - byteOffset) else fixedByteLength
    val outOfBounds: Boolean get() = buffer.detached || (if (lengthTracking) byteOffset > buffer.data.size else byteOffset + fixedByteLength > buffer.data.size)
}

/** IEEE 754 binary16 conversions (rounding to nearest, ties to even, straight from a double). */
object Half {
    fun toDouble(h: Int): Double {
        val sign = if (h and 0x8000 != 0) -1.0 else 1.0
        val e = (h shr 10) and 0x1F; val m = h and 0x3FF
        return when (e) {
            0 -> sign * m * Math.pow(2.0, -24.0)
            31 -> if (m == 0) sign * Double.POSITIVE_INFINITY else Double.NaN
            else -> sign * (1.0 + m / 1024.0) * Math.pow(2.0, (e - 15).toDouble())
        }
    }
    fun fromDouble(d: Double): Int {
        if (d.isNaN()) return 0x7E00
        val sign = if (d < 0 || (d == 0.0 && 1.0 / d < 0)) 0x8000 else 0
        val a = Math.abs(d)
        if (a >= 65520.0) return sign or 0x7C00
        if (a == 0.0) return sign
        val e = Math.getExponent(a)
        if (e < -14) { val m = Math.rint(a * 16777216.0).toInt(); return sign or m }
        val mant = a / Math.pow(2.0, e.toDouble())
        var m = Math.rint((mant - 1.0) * 1024.0).toInt(); var ee = e
        if (m == 1024) { m = 0; ee++ }
        if (ee > 15) return sign or 0x7C00
        return sign or ((ee + 15) shl 10) or m
    }
}
