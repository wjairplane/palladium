package app.palladium.engine.js

import java.math.BigInteger

class PromiseCapability(val promise: JSObject, val resolveFn: Any?, val rejectFn: Any?, val realm: Realm) {
    fun resolve(v: Any?) { realm.call(resolveFn, Undefined, arrayOf(v)) }
    fun reject(v: Any?) { realm.call(rejectFn, Undefined, arrayOf(v)) }
}

fun Array<Any?>.arg(i: Int): Any? = if (i < size) this[i] else Undefined

/**
 * The well-known symbols, one set for every realm as in the specification: an array made in a frame or a worker must stay iterable (and a
 * `toStringTag` or `hasInstance` hook must keep working) when another realm's code uses it.
 */
object WellKnownSymbols {
    @JvmField val iterator = JSSymbol("Symbol.iterator")
    @JvmField val asyncIterator = JSSymbol("Symbol.asyncIterator")
    @JvmField val hasInstance = JSSymbol("Symbol.hasInstance")
    @JvmField val toPrimitive = JSSymbol("Symbol.toPrimitive")
    @JvmField val toStringTag = JSSymbol("Symbol.toStringTag")
    @JvmField val unscopables = JSSymbol("Symbol.unscopables")
    @JvmField val species = JSSymbol("Symbol.species")
    @JvmField val isConcatSpreadable = JSSymbol("Symbol.isConcatSpreadable")
    @JvmField val match = JSSymbol("Symbol.match")
    @JvmField val matchAll = JSSymbol("Symbol.matchAll")
    @JvmField val replace = JSSymbol("Symbol.replace")
    @JvmField val search = JSSymbol("Symbol.search")
    @JvmField val split = JSSymbol("Symbol.split")
}

/** A JavaScript realm: global object, intrinsics, job queue. */
class Realm {
    companion object {
        const val LAYOUT_CREDIT_NANOS = 10_000_000_000L
        /** How long a worker's script runs before [sliceHook] lets the other tasks of the script thread in. */
        const val SLICE_NANOS = 30_000_000L
        /** `-Dpalladium.js.trace.errors`: every error object made (by the engine or by `new Error`) is printed with the top of its stack (desktop diagnostics). */
        @JvmField val TRACE_ERRORS = System.getProperty("palladium.js.trace.errors") != null
        const val GRACE_NANOS = 100_000_000L
        private val tl = ThreadLocal<Realm?>()
        fun current(): Realm = tl.get() ?: throw IllegalStateException("No current JS realm")
        fun currentOrNull(): Realm? = tl.get()
        /** Shared boxed doubles for 0..15 (function lengths and the like), so they don't cost an object each. */
        @JvmField val SMALL_NUMBERS: Array<Any> = Array(16) { it.toDouble() }
        fun enter(r: Realm): Realm? { val p = tl.get(); tl.set(r); return p }
        fun leave(p: Realm?) { tl.set(p) }
    }

    val vm = VM(this)
    /** The host's owner of this realm (the page whose window it is): lets natives find the window that called them, across frames. */
    @JvmField var hostPage: Any? = null
    /** Root of this realm's shape tree: shapes are per realm so that they die with it and compiled code shared between pages never reaches one. */
    @JvmField val emptyShape: Shape = Shape.newRoot()
    /** The shapes closures start with (names and attributes as [makeClosure] defines them), so a closure gets its slots in one go. Null with shapes off. */
    private val closureShape: Shape? = if (Shape.ENABLED) emptyShape.add("length", PC)?.add("name", PC) else null
    private val closureShapeWithPrototype: Shape? = closureShape?.add("prototype", PW)
    private val prototypeObjectShape: Shape? = if (Shape.ENABLED) emptyShape.add("constructor", PWC) else null
    /** Per-realm lazily made intrinsics of builtin objects (never keep these in static maps keyed by the realm: see StringBuiltins). */
    internal val slots = HashMap<String, Any>()

    // ---- intrinsics
    val objectProto = JSObject(null)
    val functionProto: JSFunctionBase = NativeFunction(objectProto, "", 0) { _, _, _ -> Undefined }
    val arrayProto = JSArray(objectProto)
    val stringProto = JSBoxed(objectProto, "")
    val numberProto = JSBoxed(objectProto, 0.0)
    val booleanProto = JSBoxed(objectProto, false)
    val symbolProto = JSObject(objectProto)
    val bigintProto = JSObject(objectProto)
    val errorProto = JSObject(objectProto)
    val typeErrorProto = JSObject(errorProto)
    val rangeErrorProto = JSObject(errorProto)
    val referenceErrorProto = JSObject(errorProto)
    val syntaxErrorProto = JSObject(errorProto)
    val evalErrorProto = JSObject(errorProto)
    val uriErrorProto = JSObject(errorProto)
    val aggregateErrorProto = JSObject(errorProto)
    val iteratorProto = JSObject(objectProto)
    val asyncIteratorProto = JSObject(objectProto)
    val arrayIteratorProto = JSObject(iteratorProto)
    val generatorProto = JSObject(iteratorProto)
    val asyncGeneratorProto = JSObject(asyncIteratorProto)
    val generatorFunctionProto = JSObject(functionProto)
    val asyncFunctionProto = JSObject(functionProto)
    val asyncGeneratorFunctionProto = JSObject(functionProto)
    val promiseProto = JSObject(objectProto)
    val regexpProto = JSObject(objectProto)
    val global: JSObject = if (JsDebug.undefinedGlobalRead != null) object : JSObject(objectProto) {
        override fun get(key: Any, receiver: Any?): Any? { val v = super.get(key, receiver); if (v === Undefined && key is String) JsDebug.undefinedGlobalRead?.invoke(key); return v }
    } else JSObject(objectProto)
    val globalLex = HashMap<String, Array<Any?>>()   // name -> [value, isConst]

    // well-known symbols
    val symIterator = WellKnownSymbols.iterator
    val symAsyncIterator = WellKnownSymbols.asyncIterator
    val symHasInstance = WellKnownSymbols.hasInstance
    val symToPrimitive = WellKnownSymbols.toPrimitive
    val symToStringTag = WellKnownSymbols.toStringTag
    val symUnscopables = WellKnownSymbols.unscopables
    val symSpecies = WellKnownSymbols.species
    val symIsConcatSpreadable = WellKnownSymbols.isConcatSpreadable
    val symMatch = WellKnownSymbols.match
    val symMatchAll = WellKnownSymbols.matchAll
    val symReplace = WellKnownSymbols.replace
    val symSearch = WellKnownSymbols.search
    val symSplit = WellKnownSymbols.split
    val symbolRegistry = HashMap<String, JSSymbol>()

    lateinit var evalFn: JSObject
    lateinit var promiseCtor: JSObject
    lateinit var arrayCtor: JSObject
    lateinit var objectCtor: JSObject
    lateinit var arrayValuesFn: JSObject
    lateinit var arrayIterNext: JSObject
    /** Array.prototype itself has indexed properties: holes of arrays then read through to it, so no dense-array shortcut may skip them. */
    val arrayProtoHasIndices: Boolean get() = arrayProto.dense.isNotEmpty() || arrayProto.sparseLength >= 0

    // ---- job queue
    val microtasks = ArrayDeque<() -> Unit>()
    /** (promise, reason) for each rejection still unhandled when the host checks ([PromiseOps.checkUnhandled]). */
    var onUnhandledRejection: ((JSObject, Any?) -> Unit)? = null
    var console: ((String, String) -> Unit)? = null

    init {
        functionProto.realm = this
        // the builtins are made with this realm current, so their objects join its shape tree (not dictionary mode)
        val prev = enter(this)
        try { Builtins.install(this) } finally { leave(prev) }
    }

    // ================================================================== errors
    fun makeError(proto: JSObject, msg: String): JSObject {
        val e = JSError(proto)
        e.defineData("message", msg, PWC)
        setStack(e, "${(JS.getSimple(proto, "name") as? String) ?: "Error"}: $msg")
        return e
    }
    /** `stack` as V8 writes it: [head], then one "    at fn (file:line:col)" line per frame. */
    fun setStack(e: JSObject, head: String) {
        val t = vm.jsStack()
        if (TRACE_ERRORS) System.err.println("ERR $head at " + t.take(3).joinToString(" < ") { it.toString().takeLast(90) })
        if (e is JSError) e.trace = t
        e.defineData("stack", head + if (t.isEmpty()) "\n    at <anonymous>" else t.joinToString("") { "\n    at $it" }, PWC)
    }
    /** How V8 names an object in an error: "#<Object>", "#<Foo>" (its constructor's name), "[object Array]". */
    fun objectLabel(o: Any?): String = when {
        o is JSArray -> "[object Array]"
        o is JSFunctionBase -> "function"
        o is JSObject -> {
            var name = "Object"
            try { val c = o.get("constructor", o); if (c is JSObject) { val n = c.get("name", c); if (n is String && n.isNotEmpty()) name = n } } catch (e: Throwable) {}
            "#<$name>"
        }
        else -> JS.toStringSafe(o)
    }
    /** What V8 writes for a value that isn't callable when it has no source text for it: "number 1", `string "a"`, "object", "undefined". */
    fun defaultCallSite(v: Any?): String = when (v) {
        null, Undefined -> "undefined"
        JSNull -> "object null"
        is String -> "string \"$v\""
        is Double, is Int, is Boolean -> JS.typeOf(v) + " " + JS.toStringSafe(v)
        else -> JS.typeOf(v)
    }
    /** Why `o[key] = v` failed (strict mode): V8 has a message for each reason. */
    fun setFailure(o: JSObject, key: Any): JSException {
        val k = if (key is JSSymbol) JS.toStringSafe(key) else key.toString()
        var h: JSObject? = o
        while (h != null) {
            val p = h.getOwnProperty(key)
            if (p != null) return if (p.acc != null) typeError("Cannot set property $k of ${objectLabel(o)} which has only a getter") else typeError("Cannot assign to read only property '$k' of object '${objectLabel(o)}'")
            h = h.getProto()
        }
        return typeError("Cannot add property $k, object is not extensible")
    }
    fun makeException(proto: JSObject, msg: String) = JSException(makeError(proto, msg))
    fun typeError(msg: String) = makeException(typeErrorProto, msg)
    fun rangeError(msg: String) = makeException(rangeErrorProto, msg)
    fun referenceError(msg: String) = makeException(referenceErrorProto, msg)
    fun syntaxError(msg: String) = makeException(syntaxErrorProto, msg)
    /** A SyntaxError for [e] found in [file]'s source, located there: the error report names the file, line and column. */
    fun syntaxErrorAt(e: SyntaxErrorEx, file: String): JSException {
        val ex = syntaxError((e.message ?: "Syntax error").removeSuffix(" (${e.line}:${e.col})"))
        (ex.value as? JSError)?.trace = listOf(StackLine("", file, e.line, e.col))
        return ex
    }

    // ================================================================== calls
    fun call(fn: Any?, thisArg: Any?, args: Array<Any?>): Any? {
        if (fn is JSFunctionBase) return fn.call(thisArg, args)
        if (fn is JSProxy && fn.isCallable) return fn.callProxy(thisArg, args)
        throw typeError("${vm.describeCallee(fn)} is not a function")
    }
    fun construct(ctor: JSObject, args: Array<Any?>, newTarget: JSObject = ctor): Any? {
        if (ctor is JSFunctionBase) return ctor.construct(args, newTarget)
        if (ctor is JSProxy && ctor.isConstructor) return ctor.constructProxy(args, newTarget)
        throw typeError("${vm.describeCallee(ctor)} is not a constructor")
    }

    fun ordinaryCreateFromConstructor(newTarget: JSObject, default: JSObject): JSObject = JSObject(protoFromCtor(newTarget, default), emptyShape)
    fun protoFromCtor(ctor: JSObject, default: JSObject): JSObject {
        val p = ctor.get("prototype", ctor)
        if (p is JSObject) return p
        val other = realmOfFunction(ctor)
        return if (other != null && other !== this) crossRealmIntrinsic(other, default) else default
    }
    /** The realm a function object was made in (a bound function's target's, a proxy's target's); null if it has none. A revoked proxy throws. */
    fun realmOfFunction(f: JSObject): Realm? = when (f) {
        is BoundFunction -> realmOfFunction(f.target)
        is JSProxy -> { val t = f.target ?: throw typeError("Cannot perform operation on a revoked proxy"); realmOfFunction(t) }
        is JSFunctionBase -> f.realm
        else -> null
    }
    /** What [default] (a prototype of this realm) is in [other]: found through the global constructors that own it. */
    private fun crossRealmIntrinsic(other: Realm, default: JSObject): JSObject {
        for (k in global.ownKeys()) {
            val v = global.getOwnData(k) as? JSObject ?: continue
            if (v.getOwnData("prototype") === default) return ((other.global.getOwnData(k) as? JSObject)?.getOwnData("prototype") as? JSObject) ?: default
        }
        val pairs = listOf(generatorFunctionProto to other.generatorFunctionProto, asyncFunctionProto to other.asyncFunctionProto, asyncGeneratorFunctionProto to other.asyncGeneratorFunctionProto)
        for ((mine, theirs) in pairs) if (mine === default) return theirs
        return default
    }

    fun wrapPrimitive(v: Any?): JSObject = when (v) {
        is String -> JSBoxed(stringProto, v)
        is Double -> JSBoxed(numberProto, v)
        is Int -> JSBoxed(numberProto, v.toDouble())
        is Boolean -> JSBoxed(booleanProto, v)
        is JSSymbol -> JSBoxed(symbolProto, v)
        is BigInteger -> JSBoxed(bigintProto, v)
        else -> throw typeError("Cannot convert to object")
    }

    fun instanceOf(o: Any?, c: Any?): Boolean {
        if (c !is JSObject) throw typeError("Right-hand side of 'instanceof' is not ${if (c is JSObject) "callable" else "an object"}")
        val h = c.get(symHasInstance, c)
        if (!JS.isNullish(h) && h !== hasInstanceDefault) return JS.toBoolean(call(h, c, arrayOf(o)))
        if (!c.isCallable) throw typeError("Right-hand side of 'instanceof' is not callable")
        return ordinaryHasInstance(c, o)
    }
    lateinit var hasInstanceDefault: JSObject
    fun ordinaryHasInstance(c: Any?, o: Any?): Boolean {
        if (c !is JSObject || !c.isCallable) return false
        if (c is BoundFunction) return instanceOf(o, c.target)
        if (o !is JSObject) return false
        val p = c.get("prototype", c)
        if (p !is JSObject) throw typeError("Function has non-object prototype in instanceof check")
        var x = o.getProto()
        while (x != null) { if (x === p) return true; x = x.getProto() }
        return false
    }

    // ================================================================== globals
    fun getGlobal(name: String, typeofMode: Boolean): Any? {
        globalLex[name]?.let { cell -> if (cell[0] === TDZ) throw referenceError("Cannot access '$name' before initialization"); return cell[0] }
        val gv = global.rawSlot(name)
        if (gv !== Absent && gv !is Accessor) return gv
        if (gv !== Absent || global.hasProperty(name)) return global.get(name, global)
        if (typeofMode) return Undefined
        throw referenceError("$name is not defined")
    }
    fun setGlobal(name: String, v: Any?, strict: Boolean) {
        globalLex[name]?.let { cell ->
            if (cell[0] === TDZ) throw referenceError("Cannot access '$name' before initialization")
            if (cell[1] == true) throw typeError("Assignment to constant variable.")
            cell[0] = v; return
        }
        val gf = global.rawFlags(name)
        if (gf >= 0 && gf and 8 == 0) { if (gf and PW != 0) global.writeOwn(name, v) else if (strict) throw typeError("Cannot assign to read only property '$name' of object"); return }
        if (gf < 0 && !global.hasProperty(name)) {
            if (strict) throw referenceError("$name is not defined")
            global.defineOwnProperty(name, Desc(v, writable = true, enumerable = true, configurable = true)); return
        }
        if (!global.set(name, v, global) && strict) throw typeError("Cannot assign to read only property '$name' of object")
    }
    /** [configurable]: a var made by `eval` can be deleted, one of a script can't. A global `let` of the same name makes it a SyntaxError. */
    fun declareGlobalVar(name: String, configurable: Boolean = false) {
        if (globalLex.containsKey(name)) throw syntaxError("Identifier '$name' has already been declared")
        if (!global.hasOwn(name)) global.defineOwnProperty(name, Desc(Undefined, writable = true, enumerable = true, configurable = configurable))
    }
    fun declareGlobalFunction(name: String, fn: Any?) {
        val gf = global.ownFlags(name)
        if (gf < 0 || gf and PC != 0) global.defineOwnProperty(name, Desc(fn, writable = true, enumerable = true, configurable = false))
        else global.set(name, fn, global)
    }
    fun declareGlobalLex(name: String, isConst: Boolean) {
        if (globalLex.containsKey(name)) throw syntaxError("Identifier '$name' has already been declared")
        globalLex[name] = arrayOf(TDZ, isConst)
    }
    fun initGlobalLex(name: String, v: Any?) { val c = globalLex[name]; if (c != null) c[0] = v else setGlobal(name, v, false) }

    // ================================================================== functions
    fun makeClosure(code: FunctionCode, scope: Scope?): Closure {
        val proto = when { code.isAsync && code.isGenerator -> asyncGeneratorFunctionProto; code.isGenerator -> generatorFunctionProto; code.isAsync -> asyncFunctionProto; else -> functionProto }
        val c = Closure(proto, code, scope, this)
        val plain = !code.isArrow && !code.isAsync && code.kind == "normal"
        val shape = if (code.isGenerator || plain) closureShapeWithPrototype else closureShape
        if (shape != null && prototypeObjectShape != null) {
            // the same names and attributes as the defineData calls below, stored at once in an array of the right size
            val len = if (code.length in 0..15) SMALL_NUMBERS[code.length] else code.length.toDouble()
            if (code.isGenerator) c.slots = arrayOf(len, code.name, JSObject(if (code.isAsync) asyncGeneratorProto else generatorProto))
            else if (plain) {
                val p = JSObject(objectProto, prototypeObjectShape)
                p.slots = arrayOf(c)
                c.slots = arrayOf(len, code.name, p)
            } else c.slots = arrayOf(len, code.name)
            c.shape = shape
            return c
        }
        c.defineData("length", code.length.toDouble(), PC)
        c.defineData("name", code.name, PC)
        if (code.isGenerator) c.defineData("prototype", JSObject(if (code.isAsync) asyncGeneratorProto else generatorProto), PW)
        else if (plain) {
            val p = JSObject(objectProto, emptyShape)
            p.defineData("constructor", c, PWC)
            c.defineData("prototype", p, PW)
        }
        return c
    }

    fun native(name: String, length: Int, impl: NativeImpl): NativeFunction = NativeFunction(functionProto, name, length, false, impl).also { it.realm = this }
    fun nativeCtor(name: String, length: Int, impl: NativeImpl): NativeFunction = NativeFunction(functionProto, name, length, true, impl).also { it.realm = this }

    fun createArguments(args: Array<Any?>, argc: Int, fn: Closure?, strict: Boolean): JSObject {
        val a = JSArguments(objectProto)
        for (i in 0 until argc) a.defineData(i.toString(), args[i], PWEC)
        a.defineData("length", argc.toDouble(), PWC)
        a.defineData(symIterator, arrayValuesFn, PWC)
        if (!strict && fn != null) a.defineData("callee", fn, PWC)
        else if (strict) { val t = slots["%ThrowTypeError%"]; a.defineAccessor("callee", t, t, 0) }
        return a
    }

    fun iterResult(v: Any?, done: Boolean): JSObject {
        val o = JSObject(objectProto, emptyShape)
        o.putProp("value", Prop(v, PWEC)); o.putProp("done", Prop(done, PWEC))
        return o
    }

    fun arrayIterIntact(): Boolean = arrayProto.getOwnData(symIterator) === arrayValuesFn && arrayIteratorProto.getOwnData("next") === arrayIterNext

    fun newArray(items: List<Any?> = emptyList()): JSArray { val a = JSArray(arrayProto, items.size); a.dense.addAll(items); return a }

    private val templates = java.util.IdentityHashMap<TemplateSite, JSObject>()
    /** The template object of a tagged template site: one per site and realm (the same object each time the site runs). */
    fun templateObject(site: TemplateSite): JSObject = templates.getOrPut(site) { makeTemplateObject(site) }
    private fun makeTemplateObject(site: TemplateSite): JSObject {
        val raw = newArray(site.raw)
        val cooked = newArray(site.cooked.map { it ?: Undefined })
        cooked.defineData("raw", raw, 0)
        raw.preventExtensions(); freeze(raw); freeze(cooked)
        return cooked
    }
    fun freeze(o: JSObject) {
        o.preventExtensions()
        if (!o.exotic) { o.reflagAll { f -> if (f and 8 != 0) f and PC.inv() else f and (PC or PW).inv() }; return }
        for (k in o.ownKeys()) { val p = o.getOwnProperty(k) ?: continue; if (p.isAccessor) o.defineOwnProperty(k, Desc(configurable = false)) else o.defineOwnProperty(k, Desc(configurable = false, writable = false)) }
    }
    fun seal(o: JSObject) {
        o.preventExtensions()
        if (!o.exotic) { o.reflagAll { f -> f and PC.inv() }; return }
        for (k in o.ownKeys()) o.defineOwnProperty(k, Desc(configurable = false))
    }

    lateinit var regexpFactory: (String, String) -> JSObject
    fun newRegExp(pattern: String, flags: String): JSObject = regexpFactory(pattern, flags)

    // ================================================================== promises & async
    lateinit var promiseOps: PromiseOps
    fun newPromiseCapability(): PromiseCapability = promiseOps.newCapability()
    fun enqueueMicrotask(job: () -> Unit) { microtasks.addLast(job) }

    fun runMicrotasks(limit: Int = 1_000_000) {
        var n = 0
        while (microtasks.isNotEmpty() && n++ < limit) {
            val job = microtasks.removeFirst()
            val prev = enter(this)
            try {
                if (n and 15 == 0) checkInterrupt()
                isolate { job() }
            } catch (e: ScriptTerminated) { microtasks.clear(); throw e }   // a killed promise chain must not restart on the next drain
            finally { leave(prev) }
        }
    }
    /** Set from another thread to abort the running script; [deadlineNanos] (0 = none) aborts it once passed. */
    @Volatile var interrupted = false
    @Volatile var deadlineNanos = 0L
    fun setBudget(ms: Long) { deadlineNanos = System.nanoTime() + ms * 1_000_000; lastSlice = 0L; layoutCredit = minOf(3 * ms * 1_000_000, LAYOUT_CREDIT_NANOS) }
    /** A deadline [excludeTime] never moves past (the page's load deadline); 0 = none. */
    @Volatile var hardDeadlineNanos = 0L
    private var layoutCredit = 0L
    /**
     * Engine work a script forced (a synchronous layout of a long page can take seconds on a phone) doesn't count against its
     * budget, up to three times the budget (at most [LAYOUT_CREDIT_NANOS]: three 3 s layouts on a slow phone), so a loop that forces layouts still ends.
     */
    fun excludeTime(nanos: Long) {
        val d = deadlineNanos
        if (d == 0L || nanos <= 0) return
        val add = minOf(nanos, layoutCredit); layoutCredit -= add
        val h = hardDeadlineNanos
        deadlineNanos = if (h != 0L && d + add - h > 0) maxOf(d, h) else d + add
    }
    fun clearBudget() { deadlineNanos = 0L }
    /** `finally` blocks of a script the budget ended get this long (see VM.unwindTerminated). */
    fun grantGrace() { extender = null; if (deadlineNanos != 0L) deadlineNanos = System.nanoTime() + GRACE_NANOS }
    /**
     * Asked when the deadline has passed: true lets the script go on (the callback moved [deadlineNanos]), false ends it. Set by the
     * page's script runner for work that is making progress on a visible page.
     */
    @JvmField var extender: ((Realm) -> Boolean)? = null
    /** Harness: imitate a script thread this many times slower by sleeping in proportion to the time run between checks (`PROFILE_THROTTLE`). */
    @JvmField var throttle = 1.0
    private var throttleLast = 0L; private var throttleOwed = 0L
    private fun throttleSleep() {
        val now = System.nanoTime()
        if (throttleLast != 0L && now - throttleLast < 100_000_000L) {
            throttleOwed += ((now - throttleLast) * (throttle - 1.0)).toLong()
            if (throttleOwed > 3_000_000L) { try { Thread.sleep(throttleOwed / 1_000_000L, (throttleOwed % 1_000_000L).toInt()) } catch (e: InterruptedException) { throw ScriptTerminated("script stopped") }; throttleOwed = 0 }
        }
        throttleLast = System.nanoTime()
    }
    private var pollCount = 0
    /** Amortized [checkInterrupt] for native loops that run no script (array methods, regex matching). */
    fun poll() { if ((++pollCount and 0x3FF) == 0) checkInterrupt() }
    /** Wall-clock source for `Date`; the page's script runner swaps in one that also counts skipped virtual time. */
    @JvmField var currentTimeMillis: () -> Double = { System.currentTimeMillis().toDouble() }
    private val created = System.nanoTime()
    /** The page's monotonic clock in ms (`performance.now()`, `Event.timeStamp`, animation frame and observer times); the script runner swaps in its timers' clock. */
    @JvmField var nowMillis: () -> Double = { (System.nanoTime() - created) / 1e6 }
    /**
     * Set on a worker's realm: called from [checkInterrupt] once the script has run [SLICE_NANOS] since the last call, so the worker can let the
     * other tasks of the shared script thread run in between (see WorkerRunner.yieldToPage). The time spent inside is not the script's:
     * the hook calls [pauseBudget].
     */
    @JvmField var sliceHook: (() -> Unit)? = null
    /**
     * Set by the window's script runner: told after code of another realm called a function of this one. The call may have queued timers or
     * promise jobs here, and this realm's runner only looks at its timers and microtasks after tasks of its own, so it queues a turn.
     */
    @JvmField var foreignWork: (() -> Unit)? = null
    private var lastSlice = 0L
    /** The budget does not run while something else uses the thread for [nanos] (a worker that let the page's tasks run). */
    fun pauseBudget(nanos: Long) { if (deadlineNanos != 0L && nanos > 0) deadlineNanos += nanos }
    fun checkInterrupt() {
        if (interrupted || Thread.currentThread().isInterrupted) throw ScriptTerminated("script stopped")
        sliceHook?.let { h ->
            val now = System.nanoTime()
            if (lastSlice == 0L) lastSlice = now
            else if (now - lastSlice > SLICE_NANOS) { h(); lastSlice = System.nanoTime(); if (interrupted) throw ScriptTerminated("script stopped") }
        }
        if (throttle > 1.0) throttleSleep()
        val d = deadlineNanos
        if (d != 0L && System.nanoTime() - d > 0) {
            if (extender?.invoke(this) == true) return
            // say where, so a phone log shows which loop it was
            val at = vm.jsStack(3).joinToString(" < ") { l -> (if (l.fn.isEmpty()) "" else l.fn + " ") + (if (l.file.length > 100) l.file.take(70) + "..." + l.file.takeLast(20) else l.file) + ":${l.line}:${l.col}" }
            throw ScriptTerminated("script ran too long" + if (at.isEmpty()) "" else " (at $at)")
        }
    }
    var errorReporter: ((Any?) -> Unit)? = null
    fun reportError(v: Any?) { errorReporter?.invoke(v) ?: System.err.println("Uncaught ${JSException.describe(v)}") }
    /** Told about engine faults (Kotlin exceptions from running script) that [isolate] kept from ending the whole task. */
    var internalErrorReporter: ((Throwable) -> Unit)? = null
    fun reportInternal(e: Throwable) { internalErrorReporter?.invoke(e) ?: System.err.println("Engine fault in script: $e") }
    /**
     * Run one callback among several (an event listener, a microtask, an observer callback): an uncaught JS error is reported,
     * and so is an engine fault, so the callbacks after it still run. Termination and out of memory still end the whole task.
     */
    inline fun isolate(body: () -> Unit) {
        try { body() }
        catch (e: JSException) { reportError(e.value) }
        catch (e: ScriptTerminated) { throw e }
        catch (e: OutOfMemoryError) { throw e }
        catch (e: Throwable) { reportInternal(e) }
    }

    /** Await semantics: resolve value as promise then call back. */
    fun awaitValue(v: Any?, onOk: (Any?) -> Unit, onErr: (Any?) -> Unit) = promiseOps.awaitValue(v, onOk, onErr)

    /** Synchronous await used by yield* in async generators (best effort: drains microtasks). */
    fun awaitSync(v: Any?): Any? {
        if (v !is JSObject || !promiseOps.isPromise(v)) return v
        var result: Any? = null; var err: Any? = null; var done = false; var failed = false
        awaitValue(v, { result = it; done = true }, { err = it; failed = true; done = true })
        var guard = 0
        while (!done && microtasks.isNotEmpty() && guard++ < 100000) runMicrotasks(1)
        if (failed) throw JSException(err)
        return result
    }

    lateinit var asyncGenFactory: (JSObject, Frame) -> JSObject
    fun newAsyncGenerator(proto: JSObject, f: Frame): JSObject = asyncGenFactory(proto, f)
    lateinit var asyncFromSyncFactory: (IterRecord) -> JSObject
    fun createAsyncFromSyncIterator(rec: IterRecord): JSObject = asyncFromSyncFactory(rec)

    // ================================================================== modules
    val modules = ModuleSystem(this)
    /** The modules this realm knows, by URL (inline modules aren't in it). */
    val moduleMap: HashMap<String, ModuleRecord> get() = modules.map
    fun dynamicImport(spec: Any?, referrer: String): Any? = modules.dynamicImport(spec, referrer)
    fun importMeta(file: String): JSObject = modules.importMeta(file)

    /** Compile [src] as a module named [fileName] (what errors and stacks call it) with URL [url] ([inline]: a script's own text, which shares its document's URL and isn't in [moduleMap]); a JS SyntaxError if it doesn't parse. Doesn't run it. */
    fun parseModule(src: String, fileName: String, url: String = fileName, inline: Boolean = false): ModuleRecord = modules.parse(src, fileName, url, inline)

    /** Link and evaluate a module whose graph is loaded; returns the evaluation promise. Throws a link error (SyntaxError for a missing export). */
    fun evaluateModule(rec: ModuleRecord): JSObject { modules.register(rec); modules.link(rec); return modules.evaluate(rec) }

    /** Parse, link and evaluate a module like [runScript] runs a script (no imports without a [ModuleSystem.host]): errors, also of its async part, are reported; microtasks run after. */
    fun runModule(src: String, fileName: String, url: String = fileName, inline: Boolean = false): ModuleRecord? {
        val rec = try { parseModule(src, fileName, url, inline) } catch (e: JSException) { reportError(e.value); runMicrotasks(); return null }
        runModule(rec)
        return rec
    }
    fun runModule(rec: ModuleRecord) {
        try {
            val p = evaluateModule(rec)
            awaitValue(p, {}, { e -> reportError(e) })
        } catch (e: JSException) { reportError(e.value) } catch (e: ScriptTerminated) { microtasks.clear(); throw e }
        runMicrotasks()
    }

    // ================================================================== script evaluation
    private fun compileScript(src: String, fileName: String): FunctionCode = CompiledScripts.get(fileName, src, module = false) {
        val prog = try { Parser(src).parseProgram() } catch (e: SyntaxErrorEx) { throw syntaxErrorAt(e, fileName) }
        val an = Analyzer(prog); an.run()
        try { Compiler(an, fileName).compileProgram(prog) } catch (e: IllegalStateException) { throw syntaxError(e.message ?: "Syntax error") }
    }

    /** Parse and compile [src] as a script without running it: a JS SyntaxError if it has an early error (test262 runner: negative parse tests). */
    fun checkScriptSyntax(src: String, fileName: String = "script") {
        val prev = enter(this)
        try { compileScript(src, fileName) } finally { leave(prev) }
    }

    fun evalScript(src: String, fileName: String = "script"): Any? {
        val prev = enter(this)
        try { return vm.runProgram(compileScript(src, fileName), global) } finally { leave(prev) }
    }

    /** Compile and run, reporting uncaught exceptions instead of throwing. Runs microtasks after. */
    fun runScript(src: String, fileName: String = "script"): Any? {
        val v = try { evalScript(src, fileName) } catch (e: JSException) { reportError(e.value); Undefined } catch (e: ScriptTerminated) { microtasks.clear(); throw e }
        runMicrotasks()
        return v
    }
}

/**
 * Compiled scripts kept for the session, by file name and source: the same library on the next page (a site's framework bundle,
 * Wikipedia's startup module) or the page loaded again isn't parsed and compiled again. Compiled code holds no realm state (a
 * tagged template's object is per realm), so pages share it. Small scripts and ones that call eval aren't kept; bounded by
 * [MAX_CHARS] of source, least recently used first out.
 */
object CompiledScripts {
    const val MIN_CHARS = 4096
    var MAX_CHARS = 3_000_000L
    /** A module and a script of the same name and source differ in scope and strictness: [module] is part of the key. */
    private class Key(val name: String, val src: String, val module: Boolean) {
        override fun hashCode() = (name.hashCode() * 31 + src.hashCode()) * 2 + (if (module) 1 else 0)
        override fun equals(other: Any?) = other is Key && other.module == module && other.src.length == src.length && other.name == name && other.src == src
    }
    private val map = LinkedHashMap<Key, FunctionCode>(16, 0.75f, true)
    private var chars = 0L
    @Volatile var hits = 0; private set

    fun get(name: String, src: String, module: Boolean = false, compile: () -> FunctionCode): FunctionCode {
        if (src.length < MIN_CHARS || src.length > MAX_CHARS / 4 || src.contains("eval(")) return compile()
        val k = Key(name, src, module)
        synchronized(this) { map[k]?.let { hits++; return it } }
        val code = compile()
        synchronized(this) {
            if (map.put(k, code) == null) chars += src.length
            val it = map.entries.iterator()
            while (chars > MAX_CHARS && it.hasNext()) { chars -= it.next().key.src.length; it.remove() }
        }
        return code
    }
    fun clear() = synchronized(this) { map.clear(); chars = 0 }
}
