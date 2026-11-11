package app.palladium.engine.js

class JSPromise(proto: JSObject?) : JSObject(proto) {
    @JvmField var state = 0            // 0 pending, 1 fulfilled, 2 rejected
    @JvmField var result: Any? = Undefined
    @JvmField var reactions: ArrayList<PromiseOps.Reaction>? = ArrayList(2)
    @JvmField var handled = false
    override val className get() = "Promise"
}

class PromiseOps(val r: Realm) {
    class Reaction(val cap: PromiseCapability?, val onFul: Any?, val onRej: Any?, val nativeOk: ((Any?) -> Unit)? = null, val nativeErr: ((Any?) -> Unit)? = null)

    private val unhandled = LinkedHashSet<JSPromise>()

    fun isPromise(v: Any?) = v is JSPromise

    fun newPromise(proto: JSObject = r.promiseProto) = JSPromise(proto)

    fun resolvingFunctions(p: JSPromise): Pair<NativeFunction, NativeFunction> {
        var already = false
        val res = r.native("", 1) { _, a, _ -> if (!already) { already = true; resolveWith(p, a.arg(0)) }; Undefined }
        val rej = r.native("", 1) { _, a, _ -> if (!already) { already = true; rejectPromise(p, a.arg(0)) }; Undefined }
        return res to rej
    }

    fun resolveWith(p: JSPromise, x: Any?) {
        if (x === p) { rejectPromise(p, r.makeError(r.typeErrorProto, "Chaining cycle detected for promise #<Promise>")); return }
        if (x !is JSObject) { fulfill(p, x); return }
        val then = try { x.get("then", x) } catch (e: JSException) { rejectPromise(p, e.value); return }
        if (!JS.isCallable(then)) { fulfill(p, x); return }
        r.enqueueMicrotask {
            val (res, rej) = resolvingFunctions(p)
            try { r.call(then, x, arrayOf(res, rej)) } catch (e: JSException) { r.call(rej, Undefined, arrayOf(e.value)) }
        }
    }

    fun fulfill(p: JSPromise, v: Any?) {
        if (p.state != 0) return
        val rs = p.reactions; p.state = 1; p.result = v; p.reactions = null
        rs?.forEach { rx -> r.enqueueMicrotask { runReaction(rx, false, v) } }
    }

    fun rejectPromise(p: JSPromise, reason: Any?) {
        if (p.state != 0) return
        val rs = p.reactions; p.state = 2; p.result = reason; p.reactions = null
        if (!p.handled) unhandled.add(p)
        rs?.forEach { rx -> r.enqueueMicrotask { runReaction(rx, true, reason) } }
    }

    private fun runReaction(rx: Reaction, isReject: Boolean, arg: Any?) {
        val nat = if (isReject) rx.nativeErr else rx.nativeOk
        if (nat != null) { nat(arg); return }
        if (rx.nativeOk != null || rx.nativeErr != null) return
        val handler = if (isReject) rx.onRej else rx.onFul
        val cap = rx.cap
        if (!JS.isCallable(handler)) { if (isReject) cap?.reject(arg) else cap?.resolve(arg); return }
        try { val v = r.call(handler, Undefined, arrayOf(arg)); cap?.resolve(v) } catch (e: JSException) { cap?.reject(e.value) }
    }

    fun performThen(p: JSPromise, rx: Reaction) {
        when (p.state) {
            0 -> p.reactions!!.add(rx)
            1 -> { val v = p.result; r.enqueueMicrotask { runReaction(rx, false, v) } }
            else -> { val v = p.result; unhandled.remove(p); r.enqueueMicrotask { runReaction(rx, true, v) } }
        }
        if (p.state == 0 || p.state == 1) p.handled = true
        p.handled = true
        unhandled.remove(p)
    }

    /** Report rejected promises that never got a handler (host calls this after draining microtasks). */
    fun checkUnhandled() {
        if (unhandled.isEmpty()) return
        val list = unhandled.toList(); unhandled.clear()
        for (p in list) if (!p.handled) r.onUnhandledRejection?.invoke(p, p.result)
    }

    fun newCapability(): PromiseCapability {
        val p = newPromise()
        val (res, rej) = resolvingFunctions(p)
        return PromiseCapability(p, res, rej, r)
    }

    fun newCapabilityFor(c: Any?): PromiseCapability {
        if (c === r.promiseCtor) return newCapability()
        if (!JS.isConstructor(c)) throw r.typeError("${JS.toStringSafe(c)} is not a constructor")
        var res: Any? = Undefined; var rej: Any? = Undefined
        val executor = r.native("", 2) { _, a, _ ->
            if (res !== Undefined || rej !== Undefined) throw r.typeError("Promise executor has already been invoked with non-undefined arguments")
            res = a.arg(0); rej = a.arg(1); Undefined
        }
        val p = r.construct(c as JSObject, arrayOf(executor)) as? JSObject ?: throw r.typeError("Promise constructor returned a non-object")
        if (!JS.isCallable(res) || !JS.isCallable(rej)) throw r.typeError("Promise resolve or reject function is not callable")
        return PromiseCapability(p, res, rej, r)
    }

    fun promiseResolve(c: JSObject, x: Any?): JSObject {
        if (x is JSPromise) { val xc = x.get("constructor", x); if (xc === c) return x }
        val cap = newCapabilityFor(c)
        cap.resolve(x)
        return cap.promise
    }

    fun speciesConstructor(o: JSObject, default: JSObject): JSObject {
        val c = o.get("constructor", o)
        if (c === Undefined) return default
        if (c !is JSObject) throw r.typeError("The .constructor property is not an object")
        val s = c.get(r.symSpecies, c)
        if (JS.isNullish(s)) return default
        if (JS.isConstructor(s)) return s as JSObject
        throw r.typeError("object.constructor[Symbol.species] is not a constructor")
    }

    /** Await: coerce to a promise and run callbacks as microtasks. */
    fun awaitValue(v: Any?, onOk: (Any?) -> Unit, onErr: (Any?) -> Unit) {
        val p: JSPromise = try {
            if (v is JSPromise && v.get("constructor", v) === r.promiseCtor) v
            else { val np = newPromise(); resolveWith(np, v); np }
        } catch (e: JSException) { onErr(e.value); return }
        performThen(p, Reaction(null, null, null, onOk, onErr))
    }
}

object PromiseBuiltins {
    fun install(r: Realm) = with(r) {
        val ops = PromiseOps(r)
        promiseOps = ops
        val proto = promiseProto

        val P = ctor("Promise", 1, proto) { _, a, nt ->
            if (nt == null) throw typeError("Promise constructor cannot be invoked without 'new'")
            val executor = a.arg(0)
            if (!JS.isCallable(executor)) throw typeError("Promise resolver ${JS.toStringSafe(executor)} is not a function")
            val p = ops.newPromise(protoFromCtor(nt, promiseProto))
            val (res, rej) = ops.resolvingFunctions(p)
            try { call(executor, Undefined, arrayOf(res, rej)) } catch (e: JSException) { call(rej, Undefined, arrayOf(e.value)) }
            p
        }
        promiseCtor = P
        P.defineAccessor(symSpecies, native("get [Symbol.species]", 0) { t, _, _ -> t }, Undefined, PC)

        fun ctorOf(t: Any?, what: String): JSObject = t as? JSObject ?: throw typeError("Promise.$what called on non-object")

        method(P, "resolve", 1) { t, a, _ -> ops.promiseResolve(ctorOf(t, "resolve"), a.arg(0)) }
        method(P, "reject", 1) { t, a, _ -> val cap = ops.newCapabilityFor(ctorOf(t, "reject")); cap.reject(a.arg(0)); cap.promise }
        method(P, "withResolvers", 0) { t, _, _ ->
            val cap = ops.newCapabilityFor(ctorOf(t, "withResolvers"))
            val o = JSObject(objectProto)
            o.put("promise", cap.promise); o.put("resolve", cap.resolveFn); o.put("reject", cap.rejectFn); o
        }
        method(P, "try", 1) { t, a, _ ->
            val cap = ops.newCapabilityFor(ctorOf(t, "try"))
            try { cap.resolve(call(a.arg(0), Undefined, a.copyOfRange(minOf(1, a.size), a.size))) } catch (e: JSException) { cap.reject(e.value) }
            cap.promise
        }

        fun combinator(name: String, body: (c: JSObject, cap: PromiseCapability, resolveFn: Any?, rec: IterRecord) -> Unit) {
            method(P, name, 1) { t, a, _ ->
                val c = ctorOf(t, name)
                val cap = ops.newCapabilityFor(c)
                try {
                    val resolveFn = c.get("resolve", c)
                    if (!JS.isCallable(resolveFn)) throw typeError("Promise resolve or reject function is not callable")
                    val rec = vm.getIterator(a.arg(0))
                    try { body(c, cap, resolveFn, rec) }
                    catch (e: JSException) { if (!rec.done) { rec.done = true; try { vm.closeIter(IterRecord(rec.iterator, rec.next)) } catch (x: JSException) {} }; throw e }
                } catch (e: JSException) { call(cap.rejectFn, Undefined, arrayOf(e.value)) }
                cap.promise
            }
        }
        fun step(rec: IterRecord): Any? { try { return vm.iterStep(rec) } catch (e: JSException) { rec.done = true; throw e } }
        fun invokeThen(p: Any?, vararg args: Any?) { val o = p as? JSObject ?: throw typeError("Promise resolve result is not an object"); call(o.get("then", o), o, arrayOf(*args)) }

        combinator("all") { c, cap, resolveFn, rec ->
            val values = ArrayList<Any?>(); val remaining = intArrayOf(1)
            while (true) {
                val v = step(rec); if (v === Hole) break
                val idx = values.size; values.add(Undefined)
                val next = call(resolveFn, c, arrayOf(v))
                remaining[0]++
                var called = false
                val onFul = native("", 1) { _, aa, _ -> if (!called) { called = true; values[idx] = aa.arg(0); if (--remaining[0] == 0) cap.resolve(newArray(values)) }; Undefined }
                invokeThen(next, onFul, cap.rejectFn)
            }
            if (--remaining[0] == 0) cap.resolve(newArray(values))
        }
        combinator("allSettled") { c, cap, resolveFn, rec ->
            val values = ArrayList<Any?>(); val remaining = intArrayOf(1)
            while (true) {
                val v = step(rec); if (v === Hole) break
                val idx = values.size; values.add(Undefined)
                val next = call(resolveFn, c, arrayOf(v))
                remaining[0]++
                var called = false
                fun settle(status: String, key: String, x: Any?) {
                    if (called) return; called = true
                    val o = JSObject(objectProto); o.put("status", status); o.put(key, x)
                    values[idx] = o
                    if (--remaining[0] == 0) cap.resolve(newArray(values))
                }
                invokeThen(next, native("", 1) { _, aa, _ -> settle("fulfilled", "value", aa.arg(0)); Undefined }, native("", 1) { _, aa, _ -> settle("rejected", "reason", aa.arg(0)); Undefined })
            }
            if (--remaining[0] == 0) cap.resolve(newArray(values))
        }
        combinator("any") { c, cap, resolveFn, rec ->
            val errors = ArrayList<Any?>(); val remaining = intArrayOf(1)
            fun rejectAll() {
                val e = makeError(aggregateErrorProto, "All promises were rejected")
                e.defineData("errors", newArray(errors), PWC)
                cap.reject(e)
            }
            while (true) {
                val v = step(rec); if (v === Hole) break
                val idx = errors.size; errors.add(Undefined)
                val next = call(resolveFn, c, arrayOf(v))
                remaining[0]++
                var called = false
                val onRej = native("", 1) { _, aa, _ -> if (!called) { called = true; errors[idx] = aa.arg(0); if (--remaining[0] == 0) rejectAll() }; Undefined }
                invokeThen(next, cap.resolveFn, onRej)
            }
            if (--remaining[0] == 0) rejectAll()
        }
        combinator("race") { c, cap, resolveFn, rec ->
            while (true) {
                val v = step(rec); if (v === Hole) break
                invokeThen(call(resolveFn, c, arrayOf(v)), cap.resolveFn, cap.rejectFn)
            }
        }

        method(proto, "then", 2) { t, a, _ ->
            val p = t as? JSPromise ?: throw typeError("Method Promise.prototype.then called on incompatible receiver ${JS.toStringSafe(t)}")
            val c = ops.speciesConstructor(p, P)
            val cap = if (c === P) ops.newCapability() else ops.newCapabilityFor(c)
            ops.performThen(p, PromiseOps.Reaction(cap, a.arg(0), a.arg(1)))
            cap.promise
        }
        method(proto, "catch", 1) { t, a, _ ->
            val o = t as? JSObject ?: throw typeError("Promise.prototype.catch called on non-object")
            call(o.get("then", o), t, arrayOf(Undefined, a.arg(0)))
        }
        method(proto, "finally", 1) { t, a, _ ->
            val o = t as? JSObject ?: throw typeError("Promise.prototype.finally called on non-object")
            val c = ops.speciesConstructor(o, P)
            val onFinally = a.arg(0)
            val thenF: Any?; val catchF: Any?
            if (!JS.isCallable(onFinally)) { thenF = onFinally; catchF = onFinally }
            else {
                thenF = native("", 1) { _, aa, _ ->
                    val value = aa.arg(0)
                    val res = call(onFinally, Undefined, emptyArray())
                    val pr = ops.promiseResolve(c, res)
                    call(pr.get("then", pr), pr, arrayOf(native("", 0) { _, _, _ -> value }))
                }
                catchF = native("", 1) { _, aa, _ ->
                    val reason = aa.arg(0)
                    val res = call(onFinally, Undefined, emptyArray())
                    val pr = ops.promiseResolve(c, res)
                    call(pr.get("then", pr), pr, arrayOf(native("", 0) { _, _, _ -> throw JSException(reason) }))
                }
            }
            call(o.get("then", o), t, arrayOf(thenF, catchF))
        }
        proto.defineData(symToStringTag, "Promise", PC)
        method(global, "queueMicrotask", 1) { _, a, _ ->
            val fn = a.arg(0); if (!JS.isCallable(fn)) throw typeError("The callback provided as parameter 1 is not a function")
            enqueueMicrotask { call(fn, Undefined, emptyArray()) }; Undefined
        }
    }

    /** Sequentially await [list] (optionally mapping each result), then call [done]. Used by Array.fromAsync. */
    fun chainAll(r: Realm, list: List<Any?>, mapFn: Any?, thisArg: Any?, onError: (Any?) -> Unit, done: (List<Any?>) -> Unit) {
        val out = ArrayList<Any?>()
        fun step(i: Int) {
            if (i >= list.size) { try { done(out) } catch (e: JSException) { onError(e.value) }; return }
            r.awaitValue(list[i], { v ->
                try {
                    if (mapFn !== Undefined) {
                        val m = r.call(mapFn, thisArg, arrayOf(v, i.toDouble()))
                        r.awaitValue(m, { mv -> out.add(mv); step(i + 1) }, onError)
                    } else { out.add(v); step(i + 1) }
                } catch (e: JSException) { onError(e.value) }
            }, onError)
        }
        step(0)
    }
}
