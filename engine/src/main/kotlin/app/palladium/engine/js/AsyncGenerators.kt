package app.palladium.engine.js

class JSAsyncGenerator(proto: JSObject?, val frame: Frame) : JSObject(proto) {
    class Request(val mode: Int, val value: Any?, val cap: PromiseCapability)
    var state = 0   // 0 suspendedStart, 1 suspendedYield, 2 executing, 3 awaitingReturn, 4 completed
    val queue = ArrayDeque<Request>()
    override val className get() = "AsyncGenerator"
}

object AsyncGenerators {
    private fun settleHead(r: Realm, g: JSAsyncGenerator, ok: Boolean, value: Any?, done: Boolean) {
        val req = g.queue.removeFirst()
        if (ok) req.cap.resolve(r.iterResult(value, done)) else req.cap.reject(value)
    }

    private fun step(r: Realm, g: JSAsyncGenerator, mode: Int, value: Any?) {
        val res: Any?
        try { res = r.vm.resumeFrame(g.frame, mode, value) }
        catch (e: JSException) { g.state = 4; settleHead(r, g, false, e.value, true); drain(r, g); return }
        if (res is Suspended) {
            if (res.isAwait) r.awaitValue(res.value, { v -> step(r, g, 0, v) }, { e -> step(r, g, 1, e) })
            else { g.state = 1; settleHead(r, g, true, res.value, false); drain(r, g) }
        } else { g.state = 4; settleHead(r, g, true, res, true); drain(r, g) }
    }

    /** Runs queued requests until the generator is busy or the queue is empty. */
    private fun drain(r: Realm, g: JSAsyncGenerator) {
        while (g.queue.isNotEmpty() && g.state != 2 && g.state != 3) {
            val req = g.queue.first()
            if (g.state == 0 && req.mode != 0) g.state = 4
            if (g.state == 4) {
                when (req.mode) {
                    0 -> settleHead(r, g, true, Undefined, true)
                    1 -> settleHead(r, g, false, req.value, true)
                    else -> {
                        g.state = 3
                        r.awaitValue(req.value, { v -> g.state = 4; settleHead(r, g, true, v, true); drain(r, g) }, { e -> g.state = 4; settleHead(r, g, false, e, true); drain(r, g) })
                        return
                    }
                }
                continue
            }
            val wasYield = g.state == 1
            g.state = 2
            if (wasYield && req.mode == 2) r.awaitValue(req.value, { v -> step(r, g, 2, v) }, { e -> step(r, g, 1, e) })
            else step(r, g, req.mode, req.value)
            return
        }
    }

    fun install(r: Realm) = with(r) {
        fun enqueue(t: Any?, mode: Int, value: Any?): Any? {
            val cap = newPromiseCapability()
            val g = t as? JSAsyncGenerator
            if (g == null) { cap.reject(makeError(typeErrorProto, "next method called on incompatible receiver ${JS.toStringSafe(t)}")); return cap.promise }
            g.queue.addLast(JSAsyncGenerator.Request(mode, value, cap))
            if (g.state != 2 && g.state != 3) drain(r, g)
            return cap.promise
        }
        asyncGenFactory = { proto, frame -> JSAsyncGenerator(proto, frame) }
        method(asyncGeneratorProto, "next", 1) { t, a, _ -> enqueue(t, 0, a.arg(0)) }
        method(asyncGeneratorProto, "return", 1) { t, a, _ -> enqueue(t, 2, a.arg(0)) }
        method(asyncGeneratorProto, "throw", 1) { t, a, _ -> enqueue(t, 1, a.arg(0)) }
        asyncGeneratorProto.defineData(symToStringTag, "AsyncGenerator", PC)

        // ---------------------------------------------------------------- %AsyncFromSyncIteratorPrototype%
        val afsProto = JSObject(asyncIteratorProto)
        fun continuation(result: Any?, cap: PromiseCapability, rec: IterRecord, closeOnReject: Boolean) {
            if (result !is JSObject) { cap.reject(makeError(typeErrorProto, "Iterator result ${JS.toStringSafe(result)} is not an object")); return }
            val done = try { JS.toBoolean(result.get("done", result)) } catch (e: JSException) { cap.reject(e.value); return }
            val value = try { result.get("value", result) } catch (e: JSException) { cap.reject(e.value); return }
            val wrapper = try { promiseOps.promiseResolve(promiseCtor, value) } catch (e: JSException) {
                if (!done && closeOnReject) try { vm.closeIter(rec) } catch (x: JSException) {}
                cap.reject(e.value); return
            }
            val onFul = native("", 1) { _, a, _ -> iterResult(a.arg(0), done) }
            val onRej: Any? = if (done || !closeOnReject) Undefined else native("", 1) { _, a, _ -> try { vm.closeIter(rec) } catch (x: JSException) {}; throw JSException(a.arg(0)) }
            promiseOps.performThen(wrapper as JSPromise, PromiseOps.Reaction(cap, onFul, onRej))
        }
        asyncFromSyncFactory = { rec -> val o = JSObject(afsProto); o.host = rec; o }
        method(afsProto, "next", 1) { t, a, _ ->
            val rec = (t as JSObject).host as IterRecord
            val cap = newPromiseCapability()
            try {
                val res: Any? = if (rec.array != null) {
                    val v = vm.iterStep(rec)
                    if (v === Hole) iterResult(Undefined, true) else iterResult(v, false)
                } else call(rec.next, rec.iterator, if (a.isEmpty()) emptyArray() else arrayOf(a[0]))
                continuation(res, cap, rec, true)
            } catch (e: JSException) { cap.reject(e.value) }
            cap.promise
        }
        method(afsProto, "return", 1) { t, a, _ ->
            val rec = (t as JSObject).host as IterRecord
            val cap = newPromiseCapability()
            try {
                if (rec.array != null) { rec.done = true; cap.resolve(iterResult(a.arg(0), true)); return@method cap.promise }
                val it = rec.iterator as JSObject
                val ret = it.get("return", it)
                if (JS.isNullish(ret)) cap.resolve(iterResult(a.arg(0), true))
                else continuation(call(ret, it, if (a.isEmpty()) emptyArray() else arrayOf(a[0])), cap, rec, false)
            } catch (e: JSException) { cap.reject(e.value) }
            cap.promise
        }
        method(afsProto, "throw", 1) { t, a, _ ->
            val rec = (t as JSObject).host as IterRecord
            val cap = newPromiseCapability()
            try {
                if (rec.array != null) { rec.done = true; cap.reject(a.arg(0)); return@method cap.promise }
                val it = rec.iterator as JSObject
                val th = it.get("throw", it)
                if (JS.isNullish(th)) {
                    rec.done = false
                    try { vm.closeIter(rec) } catch (x: JSException) {}
                    cap.reject(makeError(typeErrorProto, "The iterator does not provide a 'throw' method"))
                } else continuation(call(th, it, if (a.isEmpty()) emptyArray() else arrayOf(a[0])), cap, rec, true)
            } catch (e: JSException) { cap.reject(e.value) }
            cap.promise
        }
    }
}
