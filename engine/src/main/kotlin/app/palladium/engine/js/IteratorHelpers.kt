package app.palladium.engine.js

class JSIterHelper(proto: JSObject?, val nextFn: () -> Any?, val closeFn: () -> Unit) : JSObject(proto) {
    var done = false
    var running = false
    override val className get() = "Iterator Helper"
}

object IteratorHelpers {
    fun install(r: Realm, iterCtor: JSObject) = with(r) {
        val helperProto = JSObject(iteratorProto)
        val wrapProto = JSObject(iteratorProto)

        method(helperProto, "next", 0) { t, _, _ ->
            val h = t as? JSIterHelper ?: throw typeError("Iterator Helper next called on incompatible receiver")
            if (h.running) throw typeError("Generator is already running")
            if (h.done) return@method iterResult(Undefined, true)
            h.running = true
            try {
                val v = h.nextFn()
                if (v === Hole) { h.done = true; iterResult(Undefined, true) } else iterResult(v, false)
            } catch (e: Throwable) { h.done = true; throw e } finally { h.running = false }
        }
        method(helperProto, "return", 0) { t, _, _ ->
            val h = t as? JSIterHelper ?: throw typeError("Iterator Helper return called on incompatible receiver")
            if (!h.done) { h.done = true; h.closeFn() }
            iterResult(Undefined, true)
        }
        helperProto.defineData(symToStringTag, "Iterator Helper", PC)

        fun direct(t: Any?, m: String): IterRecord {
            val o = t as? JSObject ?: throw typeError("Iterator.prototype.$m called on non-object")
            return IterRecord(o, o.get("next", o))
        }
        fun closeQuiet(rec: IterRecord) { try { vm.closeIter(rec) } catch (e: JSException) {} }
        fun guard(rec: IterRecord, f: () -> Any?): Any? { try { return f() } catch (e: JSException) { closeQuiet(rec); throw e } }
        fun helper(rec: IterRecord, next: () -> Any?): JSIterHelper = JSIterHelper(helperProto, next) { vm.closeIter(rec) }
        fun limitArg(v: Any?, rec: IterRecord): Double {
            val n = try { JS.toNumber(v) } catch (e: JSException) { closeQuiet(rec); throw e }
            if (n.isNaN()) { closeQuiet(rec); throw rangeError("${JS.toStringSafe(v)} must be positive") }
            val i = JS.toIntegerOrInfinity(n)
            if (i < 0) { closeQuiet(rec); throw rangeError("${JS.toStringSafe(v)} must be positive") }
            return i
        }
        fun fnOrClose(v: Any?, rec: IterRecord): JSObject { if (!JS.isCallable(v)) { closeQuiet(rec); throw typeError("${JS.toStringSafe(v)} is not a function") }; return v as JSObject }

        method(iteratorProto, "map", 1) { t, a, _ ->
            val rec = direct(t, "map"); val fn = fnOrClose(a.arg(0), rec); var n = 0.0
            helper(rec) { val v = vm.iterStep(rec); if (v === Hole) Hole else guard(rec) { call(fn, Undefined, arrayOf(v, n++)) } }
        }
        method(iteratorProto, "filter", 1) { t, a, _ ->
            val rec = direct(t, "filter"); val fn = fnOrClose(a.arg(0), rec); var n = 0.0
            helper(rec) {
                var out: Any? = Hole
                while (true) {
                    val v = vm.iterStep(rec); if (v === Hole) break
                    if (JS.toBoolean(guard(rec) { call(fn, Undefined, arrayOf(v, n++)) })) { out = v; break }
                }
                out
            }
        }
        method(iteratorProto, "take", 1) { t, a, _ ->
            val rec = direct(t, "take"); var remaining = limitArg(a.arg(0), rec)
            helper(rec) {
                if (remaining <= 0) { vm.closeIter(rec); Hole }
                else { if (remaining != Double.POSITIVE_INFINITY) remaining--; vm.iterStep(rec) }
            }
        }
        method(iteratorProto, "drop", 1) { t, a, _ ->
            val rec = direct(t, "drop"); var remaining = limitArg(a.arg(0), rec)
            helper(rec) {
                var end = false
                while (remaining > 0) { if (remaining != Double.POSITIVE_INFINITY) remaining--; if (vm.iterStep(rec) === Hole) { end = true; break } }
                if (end) Hole else vm.iterStep(rec)
            }
        }
        method(iteratorProto, "flatMap", 1) { t, a, _ ->
            val rec = direct(t, "flatMap"); val fn = fnOrClose(a.arg(0), rec); var n = 0.0
            var inner: IterRecord? = null
            val h = JSIterHelper(helperProto, {
                var out: Any? = Hole
                while (true) {
                    val cur = inner
                    if (cur != null) {
                        val v = try { vm.iterStep(cur) } catch (e: JSException) { closeQuiet(rec); throw e }
                        if (v === Hole) { inner = null; continue }
                        out = v; break
                    }
                    val v = vm.iterStep(rec); if (v === Hole) break
                    inner = guard(rec) {
                        val mapped = call(fn, Undefined, arrayOf(v, n++))
                        if (mapped !is JSObject) throw typeError("${JS.toStringSafe(mapped)} is not an object")
                        val m = vm.getMethod(mapped, symIterator)
                        if (m == null) IterRecord(mapped, mapped.get("next", mapped))
                        else { val it = call(m, mapped, emptyArray()) as? JSObject ?: throw typeError("Result of the Symbol.iterator method is not an object"); IterRecord(it, it.get("next", it)) }
                    } as IterRecord
                }
                out
            }) { inner?.let { closeQuiet(it) }; vm.closeIter(rec) }
            h
        }
        method(iteratorProto, "reduce", 1) { t, a, _ ->
            val rec = direct(t, "reduce"); val fn = fnOrClose(a.arg(0), rec); var n = 0.0
            var acc: Any?
            if (a.size > 1) acc = a[1] else {
                val first = vm.iterStep(rec); if (first === Hole) throw typeError("Reduce of empty iterator with no initial value")
                acc = first; n = 1.0
            }
            while (true) { val v = vm.iterStep(rec); if (v === Hole) break; val cur = acc; acc = guard(rec) { call(fn, Undefined, arrayOf(cur, v, n++)) } }
            acc
        }
        method(iteratorProto, "toArray", 0) { t, _, _ ->
            val rec = direct(t, "toArray"); val out = ArrayList<Any?>()
            while (true) { val v = vm.iterStep(rec); if (v === Hole) break; out.add(v) }
            newArray(out)
        }
        method(iteratorProto, "forEach", 1) { t, a, _ ->
            val rec = direct(t, "forEach"); val fn = fnOrClose(a.arg(0), rec); var n = 0.0
            while (true) { val v = vm.iterStep(rec); if (v === Hole) break; guard(rec) { call(fn, Undefined, arrayOf(v, n++)) } }
            Undefined
        }
        fun searchImpl(name: String, stopWhen: Boolean, onStop: (Any?) -> Any?, whenExhausted: Any?) = method(iteratorProto, name, 1) { t, a, _ ->
            val rec = direct(t, name); val fn = fnOrClose(a.arg(0), rec); var n = 0.0
            var res: Any? = whenExhausted
            while (true) {
                val v = vm.iterStep(rec); if (v === Hole) break
                if (JS.toBoolean(guard(rec) { call(fn, Undefined, arrayOf(v, n++)) }) == stopWhen) { res = onStop(v); closeQuiet(rec); break }
            }
            res
        }
        searchImpl("some", true, { true }, false)
        searchImpl("every", false, { false }, true)
        searchImpl("find", true, { it }, Undefined)

        // Iterator.from
        method(wrapProto, "next", 0) { t, _, _ ->
            val rec = (t as JSObject).host as IterRecord
            call(rec.next, rec.iterator, emptyArray())
        }
        method(wrapProto, "return", 0) { t, _, _ ->
            val rec = (t as JSObject).host as IterRecord
            val it = rec.iterator as JSObject
            val ret = it.get("return", it)
            if (JS.isNullish(ret)) iterResult(Undefined, true) else call(ret, it, emptyArray())
        }
        method(iterCtor, "from", 1) { _, a, _ ->
            val o = a.arg(0)
            if (o !is JSObject && o !is String) throw typeError("${JS.toStringSafe(o)} is not an object")
            val m = vm.getMethod(o, symIterator)
            val it: JSObject = if (m != null) (call(m, o, emptyArray()) as? JSObject ?: throw typeError("Result of the Symbol.iterator method is not an object")) else (o as? JSObject ?: throw typeError("${JS.toStringSafe(o)} is not an object"))
            if (ordinaryHasInstance(iterCtor, it)) it
            else { val w = JSObject(wrapProto); w.host = IterRecord(it, it.get("next", it)); w }
        }
        iteratorProto.defineData(symToStringTag, "Iterator", PC)
    }
}
