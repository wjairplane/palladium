package app.palladium.engine.js

class JSArrayIterator(proto: JSObject?, val target: JSObject, val kind: Int) : JSObject(proto) { var i = 0L; var done = false; override val className get() = "Array Iterator" }

object ArrayBuiltins {
    fun install(r: Realm) = with(r) {
        val P = arrayProto
        val A = ctor("Array", 1, P) { _, a, nt ->
            val proto = if (nt != null) protoFromCtor(nt, arrayProto) else arrayProto
            val arr = JSArray(proto)
            if (a.size == 1 && (a[0] is Double)) {
                val n = a[0] as Double
                if (n < 0 || n != Math.floor(n) || n > 4294967295.0) throw rangeError("Invalid array length")
                arr.setLength(n.toLong())
            } else for (v in a) arr.dense.add(v)
            arr
        }
        arrayCtor = A
        val speciesGetter = native("get [Symbol.species]", 0) { t, _, _ -> t }
        slots["Array.species"] = speciesGetter
        A.defineAccessor(symSpecies, speciesGetter, Undefined, PC)
        method(A, "isArray", 1) { _, a, _ -> isArray(a.arg(0)) }
        method(A, "of", 0) { t, a, _ -> val res = constructArrayLike(r, t, a.size.toLong()); for ((i, v) in a.withIndex()) createProp(res, i.toLong(), v); setLen(r, res, a.size.toLong()); res }
        method(A, "from", 1) { t, a, _ ->
            val items = a.arg(0); val mapFn = a.arg(1); val thisArg = a.arg(2)
            if (mapFn !== Undefined && !JS.isCallable(mapFn)) throw typeError("${JS.toStringSafe(mapFn)} is not a function")
            val usingIter = if (items is JSObject || items is String) vm.getMethod(items, symIterator) else null
            if (usingIter != null) {
                val res = if (JS.isConstructor(t) && t !== A) construct(t as JSObject, NO_ARGS) as JSObject else JSArray(arrayProto)
                var k = 0L
                if (res is JSArray && items is JSArray && res.proto === arrayProto && mapFn === Undefined && arrayIterIntact() && items.sparseLength < 0) {
                    for (v in items.dense) res.dense.add(if (v === Hole) Undefined else v); return@method res
                }
                vm.iterate(items) { v -> createProp(res, k, if (mapFn !== Undefined) call(mapFn, thisArg, arrayOf(v, k.toDouble())) else v); k++; true }
                setLen(r, res, k); res
            } else {
                val src = JS.toObject(items); val len = lengthOf(src)
                val res = constructArrayLike(r, t, len)
                for (k in 0 until len) { val v = src.get(k.toString(), src); createProp(res, k, if (mapFn !== Undefined) call(mapFn, thisArg, arrayOf(v, k.toDouble())) else v) }
                setLen(r, res, len); res
            }
        }
        method(A, "fromAsync", 1) { t, a, _ ->
            val cap = newPromiseCapability()
            val items = a.arg(0); val mapFn = a.arg(1); val thisArg = a.arg(2)
            fun closeAsync(rec: IterRecord, err: Any?) {
                // IfAbruptCloseAsyncIterator: call return() and wait for it, then reject with the original error
                try {
                    val it = rec.iterator as JSObject; val ret = it.get("return", it)
                    if (JS.isNullish(ret)) { cap.reject(err); return }
                    awaitValue(call(ret, it, NO_ARGS), { cap.reject(err) }, { cap.reject(err) })
                } catch (e: JSException) { cap.reject(err) }
            }
            try {
                val mapping = mapFn !== Undefined
                if (mapping && !JS.isCallable(mapFn)) throw typeError("${JS.toStringSafe(mapFn)} is not a function")
                val usingAsync = vm.getMethod(items, symAsyncIterator)
                val usingSync = if (usingAsync == null) vm.getMethod(items, symIterator) else null
                if (usingAsync != null || usingSync != null) {
                    val res = if (JS.isConstructor(t)) construct(t as JSObject, NO_ARGS) as JSObject else JSArray(arrayProto)
                    val rec: IterRecord = if (usingAsync != null) {
                        val it = call(usingAsync, items, NO_ARGS) as? JSObject ?: throw typeError("Result of the Symbol.asyncIterator method is not an object")
                        IterRecord(it, it.get("next", it))
                    } else {
                        val it = call(usingSync, items, NO_ARGS) as? JSObject ?: throw typeError("Result of the Symbol.iterator method is not an object")
                        val wrapped = createAsyncFromSyncIterator(IterRecord(it, it.get("next", it))) as JSObject
                        IterRecord(wrapped, wrapped.get("next", wrapped))
                    }
                    fun loop(k: Long) {
                        try {
                            val nr = call(rec.next, rec.iterator, NO_ARGS)
                            awaitValue(nr, { nextResult ->
                                try {
                                    if (nextResult !is JSObject) throw typeError("Iterator result ${JS.toStringSafe(nextResult)} is not an object")
                                    if (JS.toBoolean(nextResult.get("done", nextResult))) { setLen(r, res, k); cap.resolve(res); return@awaitValue }
                                    val nv = nextResult.get("value", nextResult)
                                    if (!mapping) { try { createPropStrict(res, k, nv) } catch (e: JSException) { closeAsync(rec, e.value); return@awaitValue }; loop(k + 1); return@awaitValue }
                                    val mapped = try { call(mapFn, thisArg, arrayOf(nv, k.toDouble())) } catch (e: JSException) { closeAsync(rec, e.value); return@awaitValue }
                                    awaitValue(mapped, { mv ->
                                        try { createPropStrict(res, k, mv) } catch (e: JSException) { closeAsync(rec, e.value); return@awaitValue }
                                        loop(k + 1)
                                    }, { e -> closeAsync(rec, e) })
                                } catch (e: JSException) { cap.reject(e.value) }
                            }, { e -> cap.reject(e) })
                        } catch (e: JSException) { cap.reject(e.value) }
                    }
                    loop(0)
                } else {
                    val src = JS.toObject(items); val len = lengthOf(src)
                    val res = if (JS.isConstructor(t)) construct(t as JSObject, arrayOf(len.toDouble())) as JSObject else JSArray(arrayProto)
                    fun loop(k: Long) {
                        try {
                            if (k >= len) { setLen(r, res, len); cap.resolve(res); return }
                            val kv = src.get(k.toString(), src)
                            awaitValue(kv, { v ->
                                try {
                                    if (!mapping) { createPropStrict(res, k, v); loop(k + 1); return@awaitValue }
                                    val mapped = call(mapFn, thisArg, arrayOf(v, k.toDouble()))
                                    awaitValue(mapped, { mv -> try { createPropStrict(res, k, mv); loop(k + 1) } catch (e: JSException) { cap.reject(e.value) } }, { e -> cap.reject(e) })
                                } catch (e: JSException) { cap.reject(e.value) }
                            }, { e -> cap.reject(e) })
                        } catch (e: JSException) { cap.reject(e.value) }
                    }
                    loop(0)
                }
            } catch (e: JSException) { cap.reject(e.value) }
            cap.promise
        }

        fun obj(t: Any?, m: String) = toObj(t, "Array.prototype.$m")
        fun dense(o: JSObject): JSArray? = if (o is JSArray && o.sparseLength < 0 && o.proto === arrayProto && !arrayProtoHasIndices) o else null
        fun get(o: JSObject, i: Long): Any? { poll(); val d = dense(o); if (d != null && i < d.dense.size) { val v = d.dense[i.toInt()]; if (v !== Hole) return v }; return o.get(i.toString(), o) }
        fun has(o: JSObject, i: Long): Boolean { poll(); val d = dense(o); if (d != null) return i < d.dense.size && d.dense[i.toInt()] !== Hole; return o.hasProperty(i.toString()) }
        fun set(o: JSObject, i: Long, v: Any?) { poll(); val d = dense(o); if (d != null && i < d.dense.size) { d.dense[i.toInt()] = v; return }; if (!o.set(i.toString(), v, o)) throw setFailure(o, i.toString()) }
        fun del(o: JSObject, i: Long) { if (!o.delete(i.toString())) throw typeError("Cannot delete property '$i' of ${objectLabel(o)}") }
        fun relIndex(v: Any?, len: Long, def: Long): Long { if (v === Undefined) return def; val d = JS.toIntegerOrInfinity(v); return if (d < 0) maxOf(0.0, len + d).toLong() else minOf(d, len.toDouble()).toLong() }

        method(P, "at", 1) { t, a, _ -> val o = obj(t, "at"); val len = lengthOf(o); val k0 = JS.toIntegerOrInfinity(a.arg(0)); val k = if (k0 >= 0) k0 else len + k0; if (k < 0 || k >= len) Undefined else get(o, k.toLong()) }
        method(P, "push", 1) { t, a, _ ->
            val o = obj(t, "push")
            if (o is JSArray && o.sparseLength < 0 && o.extensible && o.lengthWritable) { for (v in a) o.dense.add(v); return@method o.dense.size.toDouble() }
            var len = lengthOf(o); for (v in a) { set(o, len, v); len++ }; setLen(r, o, len); len.toDouble()
        }
        method(P, "pop", 0) { t, _, _ ->
            val o = obj(t, "pop")
            if (dense(o) != null && (o as JSArray).lengthWritable) { if (o.dense.isEmpty()) return@method Undefined; val v = o.dense.removeAt(o.dense.size - 1); return@method if (v === Hole) Undefined else v }
            val len = lengthOf(o); if (len == 0L) { setLen(r, o, 0); Undefined } else { val v = get(o, len - 1); del(o, len - 1); setLen(r, o, len - 1); v }
        }
        method(P, "shift", 0) { t, _, _ ->
            val o = obj(t, "shift")
            if (dense(o) != null && (o as JSArray).lengthWritable) { if (o.dense.isEmpty()) return@method Undefined; val v = o.dense.removeAt(0); return@method if (v === Hole) Undefined else v }
            val len = lengthOf(o); if (len == 0L) { setLen(r, o, 0); return@method Undefined }
            val first = get(o, 0)
            for (k in 1 until len) { if (has(o, k)) set(o, k - 1, get(o, k)) else del(o, k - 1) }
            del(o, len - 1); setLen(r, o, len - 1); first
        }
        method(P, "unshift", 1) { t, a, _ ->
            val o = obj(t, "unshift")
            if (dense(o) != null && (o as JSArray).lengthWritable && o.extensible) { o.dense.addAll(0, a.toList()); return@method o.dense.size.toDouble() }
            val len = lengthOf(o); val n = a.size
            for (k in len - 1 downTo 0) { if (has(o, k)) set(o, k + n, get(o, k)) else del(o, k + n) }
            for ((i, v) in a.withIndex()) set(o, i.toLong(), v)
            setLen(r, o, len + n); (len + n).toDouble()
        }
        method(P, "slice", 2) { t, a, _ ->
            val o = obj(t, "slice"); val len = lengthOf(o)
            val s = relIndex(a.arg(0), len, 0); val e = relIndex(a.arg(1), len, len)
            val d = dense(o)
            if (d != null && speciesDefault(r, o)) { val res = JSArray(arrayProto); if (e > s) res.dense.addAll(d.dense.subList(s.toInt(), minOf(e.toInt(), d.dense.size))); return@method res }
            val res = arraySpeciesCreate(r, o, maxOf(0, e - s))
            var n = 0L
            for (k in s until e) { if (has(o, k)) createProp(res, n, get(o, k)); n++ }
            setLen(r, res, n); res
        }
        method(P, "splice", 2) { t, a, _ ->
            val o = obj(t, "splice"); val len = lengthOf(o)
            val start = relIndex(a.arg(0), len, 0)
            val delCount = if (a.isEmpty()) 0L else if (a.size == 1) len - start else minOf(maxOf(JS.toIntegerOrInfinity(a.arg(1)), 0.0), (len - start).toDouble()).toLong()
            val items = if (a.size > 2) a.copyOfRange(2, a.size) else NO_ARGS
            val d = dense(o)
            if (d != null && speciesDefault(r, o) && d.lengthWritable) {
                val removed = JSArray(arrayProto)
                val sub = d.dense.subList(start.toInt(), (start + delCount).toInt())
                removed.dense.addAll(sub.map { if (it === Hole) Hole else it }); sub.clear()
                d.dense.addAll(start.toInt(), items.toList())
                return@method removed
            }
            val removed = arraySpeciesCreate(r, o, delCount)
            for (k in 0 until delCount) if (has(o, start + k)) createProp(removed, k, get(o, start + k))
            setLen(r, removed, delCount)
            val ic = items.size.toLong()
            if (ic < delCount) {
                for (k in start until len - delCount) { val from = k + delCount; val to = k + ic; if (has(o, from)) set(o, to, get(o, from)) else del(o, to) }
                for (k in len downTo len - delCount + ic + 1) del(o, k - 1)
            } else if (ic > delCount) {
                for (k in len - delCount downTo start + 1) { val from = k + delCount - 1; val to = k + ic - 1; if (has(o, from)) set(o, to, get(o, from)) else del(o, to) }
            }
            for ((i, v) in items.withIndex()) set(o, start + i, v)
            setLen(r, o, len - delCount + ic)
            removed
        }
        method(P, "concat", 1) { t, a, _ ->
            val o = obj(t, "concat")
            val res = arraySpeciesCreate(r, o, 0)
            var n = 0L
            for (item in listOf<Any?>(o) + a.toList()) {
                val spreadable = item is JSObject && run { val s = item.get(symIsConcatSpreadable, item); if (s !== Undefined) JS.toBoolean(s) else isArray(item) }
                if (spreadable) {
                    val e = item as JSObject
                    if (e is JSArray && e.sparseLength < 0 && res is JSArray && res.sparseLength < 0 && res.dense.size.toLong() == n) { res.dense.addAll(e.dense); n += e.dense.size; continue }
                    val len = lengthOf(e)
                    for (k in 0 until len) { if (e.hasProperty(k.toString())) createProp(res, n, e.get(k.toString(), e)); n++ }
                } else { createProp(res, n, item); n++ }
            }
            setLen(r, res, n); res
        }
        method(P, "join", 1) { t, a, _ ->
            val o = obj(t, "join")
            val sep = if (a.arg(0) === Undefined) "," else JS.toString(a.arg(0))
            if (!joinStack.add(o)) return@method ""
            try {
                val len = lengthOf(o); val sb = StringBuilder()
                for (k in 0 until len) { if (k > 0) sb.append(sep); val v = get(o, k); if (!JS.isNullish(v)) sb.append(JS.toString(v)); if (sb.length > JS.MAX_STRING) throw rangeError("Invalid string length") }
                sb.toString()
            } finally { joinStack.remove(o) }
        }
        method(P, "toString", 0) { t, _, _ -> val o = obj(t, "toString"); val j = o.get("join", o); if (JS.isCallable(j)) call(j, o, NO_ARGS) else Builtins.objectToString(r, o) }
        method(P, "toLocaleString", 0) { t, _, _ -> val o = obj(t, "toLocaleString"); if (!joinStack.add(o)) return@method ""; try { (0 until lengthOf(o)).joinToString(",") { k -> val v = get(o, k); if (JS.isNullish(v)) "" else JS.toString(vm.callValue(vm.getProp(v, "toLocaleString"), v, NO_ARGS)) } } finally { joinStack.remove(o) } }
        method(P, "reverse", 0) { t, _, _ ->
            val o = obj(t, "reverse")
            val d = dense(o); if (d != null) { d.dense.reverse(); return@method d }
            val len = lengthOf(o)
            var lo = 0L; var hi = len - 1
            while (lo < hi) { val lv = has(o, lo); val hv = has(o, hi); val l = if (lv) get(o, lo) else null; val h = if (hv) get(o, hi) else null
                if (hv) set(o, lo, h) else del(o, lo); if (lv) set(o, hi, l) else del(o, hi); lo++; hi-- }
            o
        }
        method(P, "indexOf", 1) { t, a, _ ->
            val o = obj(t, "indexOf"); val len = lengthOf(o); if (len == 0L) return@method -1.0
            var n = JS.toIntegerOrInfinity(a.arg(1)); if (n >= len) return@method -1.0
            var k = if (n >= 0) n.toLong() else maxOf(len + n, 0.0).toLong()
            val target = a.arg(0)
            while (k < len) { if (has(o, k) && JS.strictEquals(get(o, k), target)) return@method k.toDouble(); k++ }
            -1.0
        }
        method(P, "lastIndexOf", 1) { t, a, _ ->
            val o = obj(t, "lastIndexOf"); val len = lengthOf(o); if (len == 0L) return@method -1.0
            val n = if (a.size > 1) JS.toIntegerOrInfinity(a[1]) else (len - 1).toDouble()
            var k = if (n >= 0) minOf(n, (len - 1).toDouble()).toLong() else (len + n).toLong()
            val target = a.arg(0)
            while (k >= 0) { if (has(o, k) && JS.strictEquals(get(o, k), target)) return@method k.toDouble(); k-- }
            -1.0
        }
        method(P, "includes", 1) { t, a, _ ->
            val o = obj(t, "includes"); val len = lengthOf(o); if (len == 0L) return@method false
            val n = JS.toIntegerOrInfinity(a.arg(1))
            var k = if (n >= 0) n.toLong() else maxOf(len + n, 0.0).toLong()
            val target = a.arg(0)
            while (k < len) { if (JS.sameValueZero(get(o, k), target)) return@method true; k++ }
            false
        }
        fun iterFn(name: String, kind: Int) = method(P, name, 1) { t, a, _ ->
            val o = obj(t, name); val len = lengthOf(o)
            val fn = fnArg(a.arg(0), name); val thisArg = a.arg(1)
            when (kind) {
                0 -> { for (k in 0 until len) if (has(o, k)) call(fn, thisArg, arrayOf(get(o, k), k.toDouble(), o)); Undefined } // forEach
                1 -> { val res = arraySpeciesCreate(r, o, len); for (k in 0 until len) if (has(o, k)) createProp(res, k, call(fn, thisArg, arrayOf(get(o, k), k.toDouble(), o))); if (res is JSArray && res.sparseLength < 0) { while (res.dense.size < len) res.dense.add(Hole) } else setLen(r, res, len); res } // map
                2 -> { val res = arraySpeciesCreate(r, o, 0); var n = 0L; for (k in 0 until len) if (has(o, k)) { val v = get(o, k); if (JS.toBoolean(call(fn, thisArg, arrayOf(v, k.toDouble(), o)))) createProp(res, n++, v) }; setLen(r, res, n); res } // filter
                3 -> { for (k in 0 until len) if (has(o, k) && JS.toBoolean(call(fn, thisArg, arrayOf(get(o, k), k.toDouble(), o)))) return@method true; false } // some
                4 -> { for (k in 0 until len) if (has(o, k) && !JS.toBoolean(call(fn, thisArg, arrayOf(get(o, k), k.toDouble(), o)))) return@method false; true } // every
                5 -> { for (k in 0 until len) { val v = get(o, k); if (JS.toBoolean(call(fn, thisArg, arrayOf(v, k.toDouble(), o)))) return@method v }; Undefined } // find
                6 -> { for (k in 0 until len) { if (JS.toBoolean(call(fn, thisArg, arrayOf(get(o, k), k.toDouble(), o)))) return@method k.toDouble() }; -1.0 } // findIndex
                7 -> { for (k in len - 1 downTo 0) { val v = get(o, k); if (JS.toBoolean(call(fn, thisArg, arrayOf(v, k.toDouble(), o)))) return@method v }; Undefined } // findLast
                else -> { for (k in len - 1 downTo 0) { if (JS.toBoolean(call(fn, thisArg, arrayOf(get(o, k), k.toDouble(), o)))) return@method k.toDouble() }; -1.0 } // findLastIndex
            }
        }
        iterFn("forEach", 0); iterFn("map", 1); iterFn("filter", 2); iterFn("some", 3); iterFn("every", 4); iterFn("find", 5); iterFn("findIndex", 6); iterFn("findLast", 7); iterFn("findLastIndex", 8)
        fun reduce(name: String, right: Boolean) = method(P, name, 1) { t, a, _ ->
            val o = obj(t, name); val len = lengthOf(o); val fn = fnArg(a.arg(0), name)
            fun at(i: Long) = if (right) len - 1 - i else i   // no index list: len can be 1e9
            var i = 0L
            var acc: Any?
            if (a.size > 1) acc = a[1] else {
                while (i < len && !has(o, at(i))) i++
                if (i >= len) throw typeError("Reduce of empty array with no initial value")
                acc = get(o, at(i)); i++
            }
            while (i < len) { val k = at(i); if (has(o, k)) acc = call(fn, Undefined, arrayOf(acc, get(o, k), k.toDouble(), o)); i++ }
            acc
        }
        reduce("reduce", false); reduce("reduceRight", true)
        method(P, "fill", 1) { t, a, _ -> val o = obj(t, "fill"); val len = lengthOf(o); val s = relIndex(a.arg(1), len, 0); val e = relIndex(a.arg(2), len, len); for (k in s until e) set(o, k, a.arg(0)); o }
        method(P, "copyWithin", 2) { t, a, _ ->
            val o = obj(t, "copyWithin"); val len = lengthOf(o)
            var to = relIndex(a.arg(0), len, 0); var from = relIndex(a.arg(1), len, 0); val fin = relIndex(a.arg(2), len, len)
            var count = minOf(fin - from, len - to)
            var dir = 1
            if (from < to && to < from + count) { dir = -1; from += count - 1; to += count - 1 }
            while (count > 0) { if (has(o, from)) set(o, to, get(o, from)) else del(o, to); from += dir; to += dir; count-- }
            o
        }
        method(P, "sort", 1) { t, a, _ ->
            val cmp = a.arg(0); if (cmp !== Undefined && !JS.isCallable(cmp)) throw typeError("The comparison function must be either a function or undefined: " + JS.toStringSafe(cmp))
            val o = obj(t, "sort"); val len = lengthOf(o)
            val items = ArrayList<Any?>(); var holes = 0L
            for (k in 0 until len) if (has(o, k)) items.add(get(o, k)) else holes++
            val sorted = sortList(r, items, cmp)
            for ((i, v) in sorted.withIndex()) set(o, i.toLong(), v)
            for (k in sorted.size.toLong() until len) del(o, k)
            o
        }
        method(P, "toSorted", 1) { t, a, _ -> val cmp = a.arg(0); if (cmp !== Undefined && !JS.isCallable(cmp)) throw typeError("The comparison function must be either a function or undefined: " + JS.toStringSafe(cmp)); val o = obj(t, "toSorted"); val len = lengthOf(o); newArray(sortList(r, (0 until len).map { get(o, it) }, cmp)) }
        method(P, "toReversed", 0) { t, _, _ -> val o = obj(t, "toReversed"); val len = lengthOf(o); newArray((len - 1 downTo 0).map { get(o, it) }) }
        method(P, "with", 2) { t, a, _ -> val o = obj(t, "with"); val len = lengthOf(o); val rel = JS.toIntegerOrInfinity(a.arg(0)); val idx = if (rel >= 0) rel else len + rel; if (idx >= len || idx < 0) throw rangeError("Invalid index"); newArray((0 until len).map { if (it == idx.toLong()) a.arg(1) else get(o, it) }) }
        method(P, "toSpliced", 2) { t, a, _ ->
            val o = obj(t, "toSpliced"); val len = lengthOf(o); val start = relIndex(a.arg(0), len, 0)
            val skip = if (a.isEmpty()) 0L else if (a.size == 1) len - start else minOf(maxOf(JS.toIntegerOrInfinity(a.arg(1)), 0.0), (len - start).toDouble()).toLong()
            val out = ArrayList<Any?>(); for (k in 0 until start) out.add(get(o, k)); for (i in 2 until a.size) out.add(a[i]); for (k in start + skip until len) out.add(get(o, k))
            newArray(out)
        }
        fun flatten(target: JSArray, src: JSObject, depth: Double, mapFn: Any?, thisArg: Any?) {
            val len = lengthOf(src)
            for (k in 0 until len) {
                if (!src.hasProperty(k.toString())) continue
                var v = src.get(k.toString(), src)
                if (mapFn != null) v = call(mapFn, thisArg, arrayOf(v, k.toDouble(), src))
                if (depth > 0 && isArray(v)) flatten(target, v as JSObject, depth - 1, null, null) else target.dense.add(v)
            }
        }
        method(P, "flat", 0) { t, a, _ -> val o = obj(t, "flat"); val d = if (a.arg(0) === Undefined) 1.0 else JS.toIntegerOrInfinity(a.arg(0)); val res = JSArray(arrayProto); flatten(res, o, d, null, null); res }
        method(P, "flatMap", 1) { t, a, _ -> val o = obj(t, "flatMap"); val fn = fnArg(a.arg(0), "flatMap"); val res = JSArray(arrayProto); flatten(res, o, 1.0, fn, a.arg(1)); res }
        fun iterMethod(name: String, kind: Int): NativeFunction = method(P, name, 0) { t, _, _ -> JSArrayIterator(arrayIteratorProto, obj(t, name), kind) }
        iterMethod("keys", 0); iterMethod("entries", 2)
        arrayValuesFn = iterMethod("values", 1)
        P.defineData(symIterator, arrayValuesFn, PWC)
        val unscop = JSObject(null)
        for (n in listOf("at", "copyWithin", "entries", "fill", "find", "findIndex", "findLast", "findLastIndex", "flat", "flatMap", "includes", "keys", "toReversed", "toSorted", "toSpliced", "values")) unscop.defineData(n, true, PWEC)
        P.defineData(symUnscopables, unscop, PC)
        arrayIterNext = method(arrayIteratorProto, "next", 0) { t, _, _ ->
            val it = t as? JSArrayIterator ?: throw typeError("next method called on incompatible receiver")
            if (it.done) return@method iterResult(Undefined, true)
            val len = if (it.target is TypedArrayLike) lengthOf(it.target) else lengthOf(it.target)
            if (it.i >= len) { it.done = true; return@method iterResult(Undefined, true) }
            val k = it.i++
            when (it.kind) { 0 -> iterResult(k.toDouble(), false); 1 -> iterResult(get(it.target, k), false); else -> iterResult(newArray(listOf(k.toDouble(), get(it.target, k))), false) }
        }
        arrayIteratorProto.defineData(symToStringTag, "Array Iterator", PC)
    }

    private val joinStack = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<JSObject, Boolean>())

    fun isArray(v: Any?): Boolean = v is JSArray || (v is JSProxy && v.isArrayTarget())

    /** CreateDataPropertyOrThrow. */
    fun createPropStrict(o: JSObject, i: Long, v: Any?) {
        if (o is JSArray && o.sparseLength < 0 && i == o.dense.size.toLong() && o.extensible) { o.dense.add(v); return }
        o.defineOwnProperty(i.toString(), Desc(v, writable = true, enumerable = true, configurable = true), true)
    }
    fun createProp(o: JSObject, i: Long, v: Any?) {
        if (o is JSArray && o.sparseLength < 0 && i == o.dense.size.toLong() && o.extensible) { o.dense.add(v); return }
        o.defineOwnProperty(i.toString(), Desc(v, writable = true, enumerable = true, configurable = true), true)
    }
    fun setLen(r: Realm, o: JSObject, n: Long) { if (o is JSArray) { if (!o.lengthWritable) throw r.typeError("Cannot assign to read only property 'length' of object '[object Array]'"); if (o.length != n) o.setLength(n) } else if (!o.set("length", n.toDouble(), o)) throw r.typeError("Cannot assign to read only property 'length'") }

    fun speciesDefault(r: Realm, o: JSObject): Boolean {
        if (o !is JSArray) return false
        if (o.proto !== r.arrayProto) return false
        if (o.getOwnProperty("constructor") != null) return false
        return r.arrayProto.getOwnData("constructor") === r.arrayCtor && (r.arrayCtor.ownSlot(r.symSpecies) as? Accessor)?.get === r.slots["Array.species"]
    }

    fun arraySpeciesCreate(r: Realm, o: JSObject, len: Long): JSObject {
        if (!isArray(o)) return JSArray(r.arrayProto)
        var c = o.get("constructor", o)
        if (c is JSFunctionBase && c.isConstructor && c.realm != null && c.realm !== r && c === c.realm!!.arrayCtor) c = Undefined   // another realm's %Array%
        if (c is JSObject) { c = c.get(r.symSpecies, c); if (c === JSNull) c = Undefined }
        if (c === Undefined || c === r.arrayCtor) { val a = JSArray(r.arrayProto); return a }
        if (!JS.isConstructor(c)) throw r.typeError("object.constructor[Symbol.species] is not a constructor")
        return r.construct(c as JSObject, arrayOf(len.toDouble())) as JSObject
    }

    private fun constructArrayLike(r: Realm, t: Any?, len: Long): JSObject =
        if (JS.isConstructor(t) && t !== r.arrayCtor) r.construct(t as JSObject, arrayOf(len.toDouble())) as JSObject else JSArray(r.arrayProto)

    fun sortList(r: Realm, items: List<Any?>, cmp: Any?): List<Any?> {
        val undef = items.count { it === Undefined }
        val vals = items.filter { it !== Undefined }
        val comparator: Comparator<Any?> = if (cmp === Undefined) Comparator { x, y -> JS.toString(x).compareTo(JS.toString(y)) }
        else Comparator { x, y -> val v = JS.toNumber(r.call(cmp, Undefined, arrayOf(x, y))); if (v < 0) -1 else if (v > 0) 1 else 0 }
        val sorted = try { vals.sortedWith(comparator) } catch (e: IllegalArgumentException) { mergeSort(vals, comparator) }
        return sorted + List(undef) { Undefined }
    }
    private fun mergeSort(l: List<Any?>, c: Comparator<Any?>): List<Any?> {
        if (l.size <= 1) return l
        val m = l.size / 2; val a = mergeSort(l.subList(0, m), c); val b = mergeSort(l.subList(m, l.size), c)
        val out = ArrayList<Any?>(l.size); var i = 0; var j = 0
        while (i < a.size && j < b.size) { if (c.compare(a[i], b[j]) <= 0) out.add(a[i++]) else out.add(b[j++]) }
        while (i < a.size) out.add(a[i++]); while (j < b.size) out.add(b[j++])
        return out
    }
}
