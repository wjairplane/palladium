package app.palladium.engine.js

import java.math.BigInteger
import kotlin.math.*

class FieldDef(val key: Any, val init: Any?, val isPrivate: Boolean)
class PrivMethod(val key: PrivateKey, val fn: Any?, val kind: Int)  // 0 method 1 getter 2 setter

class Closure(proto: JSObject?, @JvmField val code: FunctionCode, @JvmField val scope: Scope?, realm: Realm) : JSFunctionBase(proto) {
    @JvmField var homeObject: JSObject? = null
    var fields: ArrayList<FieldDef>? = null
    var privateMethods: ArrayList<PrivMethod>? = null
    init { this.realm = realm; this.shape = realm.emptyShape }
    override val isConstructor: Boolean get() = !code.isArrow && !code.isAsync && !code.isGenerator && (code.kind == "normal" || code.isClassConstructor)
    override fun call(thisArg: Any?, args: Array<Any?>): Any? {
        val r = realm!!
        // called while the realm is idle: a call from another realm (a frame calling its parent's function, a port bridge delivering a message) or from the host. What it queued in [r] (timers, promise jobs) needs a turn of r's own
        if (r.vm.depth > 0) return r.vm.callFunction(this, thisArg, args)
        try { return r.vm.callFunction(this, thisArg, args) } finally { r.foreignWork?.invoke() }
    }
    override fun construct(args: Array<Any?>, newTarget: JSObject): Any? {
        val r = realm!!
        if (r.vm.depth > 0) return r.vm.constructFunction(this, args, newTarget)
        try { return r.vm.constructFunction(this, args, newTarget) } finally { r.foreignWork?.invoke() }
    }
    override fun debugName() = (getOwnData("name") as? String)?.ifEmpty { code.name.ifEmpty { "anonymous" } } ?: code.name
}

class Handler(@JvmField val type: Int, @JvmField val catchPc: Int, @JvmField val finallyPc: Int, @JvmField val sp: Int, @JvmField val scope: Scope?, @JvmField val scopeDepth: Int)

class Completion(val type: Int, val value: Any?, val target: Int = 0, val hDepth: Int = 0, val sDepth: Int = 0, val stDepth: Int = 0) {
    companion object { const val NORMAL = 0; const val THROW = 1; const val RETURN = 2; const val JUMP = 3; const val TERMINATE = 4; val NONE = Completion(NORMAL, null) }
}

class Frame(@JvmField var fn: Closure?, @JvmField var code: FunctionCode) {
    @JvmField var pc = 0
    @JvmField var stack: Array<Any?> = arrayOfNulls(if (code.stackHint > 16) code.stackHint else 16)
    @JvmField var sp = 0
    @JvmField val regs: Array<Any?> = arrayOfNulls<Any?>(code.nRegs).also { java.util.Arrays.fill(it, Undefined) }
    @JvmField var scope: Scope? = fn?.scope
    @JvmField var scopeDepth = 0
    @JvmField var thisVal: Any? = Undefined
    @JvmField var newTarget: Any? = Undefined
    @JvmField var args: Array<Any?> = NO_ARGS
    /** How many of [args] are real arguments: a pooled frame's argument buffer is reused and can be longer. */
    @JvmField var argc = 0
    /** A pooled frame's own argument buffer (the caller's operand stack is copied straight into it: no array per call). */
    @JvmField var argBuf: Array<Any?> = NO_ARGS
    @JvmField var handlers: ArrayList<Handler>? = null
    @JvmField var pending: ArrayList<Completion>? = null
    @JvmField var caller: Frame? = null
    /** The frame that was running when this one was entered from native code (not inlined): only for stack traces. */
    @JvmField var outer: Frame? = null
    @JvmField var isConstruct = false
    @JvmField var homeOverride: JSObject? = null
    @JvmField var delegate: IterRecord? = null
    /** An async generator's `yield*` is awaiting the inner iterator's result of a call made in this mode (0 next, 1 throw, 2 return); -1: not. */
    @JvmField var delegAwait = -1
    var generator: Any? = null
    /** Made by the VM's call path for reuse after it returns (see [VM.release]); [next] links the free ones. */
    @JvmField var pooled = false
    @JvmField var next: Frame? = null
    fun push(v: Any?) { if (sp == stack.size) grow(); stack[sp++] = v }
    /** The operand stack is full: double it, and tell the code how deep its frames go so the next call starts with a stack that size (see [FunctionCode.stackHint]). */
    private fun grow() { stack = stack.copyOf(sp * 2); if (code.stackHint < stack.size) code.stackHint = stack.size }
    fun pop(): Any? = stack[--sp]
    fun peek(): Any? = stack[sp - 1]
}

class Suspended(val value: Any?, val isAwait: Boolean)

/**
 * Diagnostics for pages whose scripts swallow their own errors (Google's `_DumpException` reports to the server and carries on): when [caught] is set,
 * every exception a script's `catch` receives is passed to it with the frame whose handler took it. Null (the normal case) costs one field read per caught exception.
 */
object JsDebug {
    @JvmField @Volatile var caught: ((ex: Any?, handler: Frame) -> Unit)? = null
    /** Every string passed to `eval` (direct or indirect), for finding what a page's obfuscated code generates. */
    /** Debug: called with the name of every string-keyed read of an undefined property on the global object (only when set before the realm is made). */
    @JvmField @Volatile var undefinedGlobalRead: ((name: String) -> Unit)? = null
    /** Debug: called for every string-keyed read that finds nothing on its receiver (not for reads answered from an inline cache). */
    @JvmField @Volatile var undefinedRead: ((receiver: JSObject, name: String) -> Unit)? = null
    /** Debug: every string-keyed read through the generic path (computed access), with the value found. */
    @JvmField var anyRead: ((receiver: JSObject, name: String, value: Any?) -> Unit)? = null
    /** Debug: an Error made with no message (name, the script frame that made it). */
    @JvmField @Volatile var emptyError: ((name: String, frame: Frame?) -> Unit)? = null
    /** Debug: every call of a native function (function, this, result). */
    @JvmField var nativeCall: ((fn: JSObject, thisArg: Any?, result: Any?, args: Array<Any?>) -> Unit)? = null
    /** Debug: every property read on a WindowProxy (a frame's window as another window sees it). */
    @JvmField var windowRead: ((key: Any) -> Unit)? = null
    @JvmField @Volatile var evalSource: ((src: String) -> Unit)? = null
    /** "TypeError: x is not a function at file:line:col (created) / caught at file:line:col", one line. */
    fun describeCaught(ex: Any?, handler: Frame): String {
        val what = try { JSException.describe(ex) } catch (e: Throwable) { "?" }
        val made = (ex as? JSError)?.trace?.take(if (System.getenv("JS_TRACE_DEPTH") != null) 8 else 1)?.joinToString(" < ") ?: "?"
        val c = handler.code; val pc = maxOf(handler.pc - 1, 0)
        return "$what | thrown at $made | caught in ${c.name.ifEmpty { "<anonymous>" }} (${c.fileName}:${c.lineAt(pc)}:${c.colAt(pc)})"
    }
}

/** One line of a JS stack trace. */
class StackLine(val fn: String, val file: String, val line: Int, val col: Int) {
    /** Code made by eval/Function has a [file] "eval at caller (where it was called)": V8 writes it as "eval at f (url:1:2), <anonymous>:line:col". */
    val isEval get() = file.startsWith("eval at ")
    val where get() = if (isEval) "$file, <anonymous>:$line:$col" else "$file:$line:$col"
    override fun toString() = when {
        isEval -> (if (fn.isEmpty() || fn == "<anonymous>") "eval" else fn) + " ($where)"
        fn.isEmpty() || fn == "<anonymous>" -> where
        else -> "$fn ($where)"
    }
}

/** A Kotlin exception (an engine bug) that escaped from running script, with the JS stack where it happened. Never catchable by script. */
class EngineFault(cause: Throwable, val jsStack: List<StackLine>) : RuntimeException(cause.toString(), cause)

class IterRecord(@JvmField val iterator: Any?, @JvmField val next: Any?) {
    @JvmField var done = false
    // fast path for built-in array iteration
    @JvmField var array: JSArray? = null
    @JvmField var index = 0
    @JvmField var async = false
}

class ForInIter(val obj: JSObject?, val keys: List<String>) { var i = 0 }

class JSGenerator(proto: JSObject?, val frame: Frame) : JSObject(proto) {
    var state = 0 // 0 suspendedStart 1 suspendedYield 2 executing 3 completed
    override val className get() = "Generator"
}

/** [VM.finallyOp]'s answer when the frame goes on running (its next pc is in `f.pc`). */
private val CONTINUE = Any()

class VM(val realm: Realm) {
    init { JsSampler.register(this) }
    private companion object {
        const val POOL_REGS = 72; const val POOL_DEPTH = 256
        const val POOL_BUFFER_LIMIT = 256
        const val POOL_SCRUB_INTERVAL_NS = 100_000_000L
        /** How many script-to-script calls may be open at once without a Java call each (their frames live on the heap, a few hundred bytes apiece): V8 reaches about 10,000 for a plain recursive function on its default stack, so a page tuned to it (a promise polyfill resolving synchronously through hundreds of `then`s) must not run out here first. Past it a call goes through [run] like a call from native code and the [MAX_RUN_DEPTH] limit takes over. */
        const val MAX_INLINE = 10400
    }
    /** How many `run`s of this VM are active (0: idle). */
    @JvmField var depth = 0
    /** How many `run`s may nest (a script calling a native that calls a script ...: map/forEach callbacks, thenables, getters). The script thread has 64 MB of stack and one nesting costs 3-4 KB of it (measured: forEach/map/getters/call/apply, 8 MB of stack holds about 2300), so 4000 use about 15 MB; Node allows 2500-4000 depending on the shape, 400 here broke promise libraries with a synchronous then-chain (Prebid's pbjs.Promise). A thread with less stack (a test, a worker) meets StackOverflowError first, which `run` turns into the same RangeError. */
    private val MAX_RUN_DEPTH = 4000
    private var ticks = 0
    /** Cheap amortized interrupt/deadline check: called on backward jumps and calls, so no script can run long without one. */
    private fun tick() {
        if ((++ticks and 0x3FF) != 0) return
        if (poolsDirty && System.nanoTime() - lastPoolScrub >= POOL_SCRUB_INTERVAL_NS) scrubPools()
        realm.checkInterrupt()
    }
    private val scopeTemplates = java.util.IdentityHashMap<ScopeInfo, Array<Any?>>()
    var stepBudget: Long = Long.MAX_VALUE
    var interruptCheck: (() -> Boolean)? = null

    // ================================================================== entry points
    fun runProgram(code: FunctionCode, thisVal: Any?, scope: Scope? = null): Any? {
        val f = Frame(null, code)
        f.thisVal = thisVal
        f.scope = scope
        return execute(f)
    }

    /** Run frame to completion (non-suspending code). */
    private fun execute(f: Frame): Any? {
        val r = run(f)
        if (r is Suspended) throw realm.syntaxError("Unexpected suspension")
        return r
    }

    fun callFunction(fn: Closure, thisArg: Any?, args: Array<Any?>): Any? {
        val code = fn.code
        if (code.isClassConstructor) throw realm.typeError("Class constructor ${fn.debugName()} cannot be invoked without 'new'")
        if (code.isGenerator || code.isAsync) {
            val f = newFrame(fn, thisArg, args, Undefined)
            return if (code.isGenerator) startGenerator(fn, f) else startAsync(f)
        }
        // a plain function called from native code (Array.map's callback, a timer) reuses a pooled frame too; it goes back only after a normal return
        val f = newFrame(fn, thisArg, args, Undefined, reuse = true)
        val r = execute(f)
        release(f)
        return r
    }

    fun constructFunction(fn: Closure, args: Array<Any?>, newTarget: JSObject): Any? {
        val f = newConstructFrame(fn, args, newTarget)
        val r = execute(f)
        return r
    }

    /**
     * Frames of plain calls made from the interpreter loop are reused: a call allocated a frame with its operand stack and registers
     * (about 250 bytes) that was garbage a moment later. Free frames wait per register count; a frame comes back when its function
     * returns normally (not after a throw, and never a generator's, an async function's or a constructor's: those live on).
     */
    private val freeFrames = arrayOfNulls<Frame>(POOL_REGS); private val freeCount = IntArray(POOL_REGS)
    private var poolsDirty = false
    private var lastPoolScrub = System.nanoTime()
    private fun release(f: Frame) {
        val n = f.regs.size
        if (!f.pooled || freeCount[n] >= POOL_DEPTH || f.stack.size > POOL_BUFFER_LIMIT) return
        // Registers must read undefined again. Inactive operand and argument slots are cleared in batches.
        java.util.Arrays.fill(f.regs, Undefined)
        if (f.argBuf.size > POOL_BUFFER_LIMIT) f.argBuf = NO_ARGS
        f.sp = 0; f.args = NO_ARGS; f.argc = 0; f.thisVal = Undefined; f.scope = null; f.caller = null; f.fn = null
        // rarely set: test before writing
        if (f.newTarget !== Undefined) f.newTarget = Undefined
        if (f.outer != null) f.outer = null
        if (f.handlers != null) f.handlers = null
        if (f.pending != null) f.pending = null
        if (f.homeOverride != null) f.homeOverride = null
        if (f.delegate != null) { f.delegate = null; f.delegAwait = -1 }
        if (f.generator != null) f.generator = null
        if (f.isConstruct) f.isConstruct = false
        if (f.scopeDepth != 0) f.scopeDepth = 0
        f.next = freeFrames[n]; freeFrames[n] = f; freeCount[n]++
        poolsDirty = true
    }
    /**
     * Inactive frames can keep large objects alive through stale operands or arguments. Sweep the pool at interrupt checkpoints
     * during long tasks and when a task ends. Active frames and the buffers they still use are outside the pool.
     */
    fun scrubPools() {
        if (!poolsDirty) return
        for (n in freeFrames.indices) { var f = freeFrames[n]; while (f != null) { java.util.Arrays.fill(f.stack, null); java.util.Arrays.fill(f.argBuf, null); f = f.next } }
        poolsDirty = false
        lastPoolScrub = System.nanoTime()
    }
    private fun takeFrame(fn: Closure): Frame {
        val n = fn.code.nRegs
        if (n < POOL_REGS) {
            val f = freeFrames[n]
            if (f != null) { freeFrames[n] = f.next; freeCount[n]--; f.next = null; f.fn = fn; f.code = fn.code; f.scope = fn.scope; f.pc = 0; if (f.stack.size < fn.code.stackHint) f.stack = arrayOfNulls(fn.code.stackHint); return f }
            return Frame(fn, fn.code).also { it.pooled = true }
        }
        return Frame(fn, fn.code)
    }

    private fun sloppyThis(thisArg: Any?): Any? = if (thisArg === Undefined || thisArg === JSNull || thisArg == null) realm.global else if (thisArg !is JSObject) JS.toObject(thisArg) else thisArg

    private fun newFrame(fn: Closure, thisArg: Any?, args: Array<Any?>, newTarget: Any?, reuse: Boolean = false): Frame {
        val f = if (reuse) takeFrame(fn) else Frame(fn, fn.code)
        f.args = args; f.argc = args.size
        f.thisVal = if (fn.code.strict || fn.code.isArrow) thisArg else sloppyThis(thisArg)
        f.newTarget = newTarget
        return f
    }

    private fun newConstructFrame(fn: Closure, args: Array<Any?>, newTarget: JSObject): Frame {
        val f = Frame(fn, fn.code)
        f.args = args; f.argc = args.size
        f.newTarget = newTarget
        f.isConstruct = true
        f.thisVal = if (fn.code.derived) TDZ else realm.ordinaryCreateFromConstructor(newTarget, realm.objectProto)
        return f
    }

    // ================================================================== interpreter loop
    fun run(base: Frame): Any? {
        tick()
        val outermost = depth == 0
        val prevRealm = if (outermost) Realm.enter(realm) else null
        depth++
        if (depth > MAX_RUN_DEPTH) { depth--; if (outermost) Realm.leave(prevRealm); throw realm.rangeError("Maximum call stack size exceeded") }
        var f = base
        val runStart = if (OP_PROFILE && outermost) System.nanoTime() else 0L
        val savedFrame = currentFrame; val savedInline = inlineDepth
        if (savedFrame !== base) base.outer = savedFrame
        try {
            while (true) {
                try {
                    val r = loop(f, base)
                    return r
                } catch (e: JSException) {
                    f = unwind(currentFrame ?: f, base, e.value) ?: throw e
                } catch (e: ScriptTerminated) {
                    // the time budget ran out: `finally` blocks still run (React's scheduler resets its "working" flags in one; skipped, it never schedules again)
                    f = unwindTerminated(currentFrame ?: f, base, e) ?: throw e
                } catch (e: StackOverflowError) {
                    val err = realm.makeError(realm.rangeErrorProto, "Maximum call stack size exceeded")
                    f = unwind(currentFrame ?: f, base, err) ?: throw JSException(err)
                } catch (e: RuntimeException) {
                    if (e is EngineFault) throw e
                    throw EngineFault(e, jsStack())   // an engine bug: say where in the page's script it happened, and let it end the task
                }
            }
        } finally { depth--; currentFrame = savedFrame; inlineDepth = savedInline; if (outermost) Realm.leave(prevRealm); if (OP_PROFILE && outermost) OpProfile.runNanos += System.nanoTime() - runStart }
    }

    @JvmField var currentFrame: Frame? = null
    private var inlineDepth = 0

    /** Unwind exception [ex] starting at frame [start]; returns frame to continue in, or null if it escapes [base]. */
    private fun unwind(start: Frame, base: Frame, ex: Any?): Frame? {
        var f = start
        while (true) {
            val hs = f.handlers
            while (hs != null && hs.isNotEmpty()) {
                val h = hs.removeAt(hs.size - 1)
                f.scope = h.scope; f.scopeDepth = h.scopeDepth
                if (h.type == 1) {
                    val rec = f.stack[h.sp - 1]
                    f.sp = h.sp - 1
                    if (rec is IterRecord) try { closeIter(rec) } catch (e: JSException) {}
                    continue
                }
                f.sp = h.sp
                if (h.catchPc >= 0) { JsDebug.caught?.invoke(ex, f); f.push(ex); f.pc = h.catchPc; currentFrame = f; return f }
                if (h.finallyPc >= 0) { pendingPush(f, Completion(Completion.THROW, ex)); f.pc = h.finallyPc; currentFrame = f; return f }
            }
            if (f === base) return null
            val c = f.caller ?: return null
            inlineDepth--
            f = c
            currentFrame = f
        }
    }
    /**
     * Like [unwind] for a script ended by its budget: no `catch` sees it, only `finally` blocks run (each with a short grace period of its own),
     * then it goes on up. Not for a page that is stopped or closed.
     */
    private fun unwindTerminated(start: Frame, base: Frame, ex: ScriptTerminated): Frame? {
        if (realm.interrupted || Thread.currentThread().isInterrupted) return null
        var f = start
        while (true) {
            val hs = f.handlers
            while (hs != null && hs.isNotEmpty()) {
                val h = hs.removeAt(hs.size - 1)
                f.scope = h.scope; f.scopeDepth = h.scopeDepth
                if (h.type == 1 || h.finallyPc < 0) continue
                f.sp = h.sp
                realm.grantGrace()
                pendingPush(f, Completion(Completion.TERMINATE, ex)); f.pc = h.finallyPc; currentFrame = f; return f
            }
            if (f === base) return null
            val c = f.caller ?: return null
            inlineDepth--
            f = c
            currentFrame = f
        }
    }
    private fun pendingPush(f: Frame, c: Completion) { (f.pending ?: ArrayList<Completion>().also { f.pending = it }).add(c) }

    internal fun scopeFor(info: ScopeInfo, parent: Scope?): Scope {
        val tpl = scopeTemplates.getOrPut(info) {
            val a = arrayOfNulls<Any?>(info.size)
            java.util.Arrays.fill(a, Undefined)
            for (v in info.vars.values) if (v.captured && v.slot >= 0 && (v.lexical || (v.name == "this" && info.fnKind == "derivedConstructor"))) a[v.slot] = TDZ
            a
        }
        return Scope(parent, tpl.copyOf(), info)
    }

    internal fun importValue(r: ImportRef, name: Any?): Any? {
        val v = r.scope.slots[r.slot]
        if (v === TDZ) throw tdzError(name)
        return v
    }

    /** Runs a module's hoisting code ([ModuleInfo.init]) in its environment. */
    fun runModuleInit(code: FunctionCode, env: Scope) { runProgram(code, Undefined, env) }

    /** Runs a module's body in [env]: a plain module runs to its end (null returned), one with top-level await returns the promise of its completion. */
    fun runModuleBody(code: FunctionCode, env: Scope): JSObject? {
        val f = Frame(null, code)
        f.thisVal = Undefined
        f.scope = env
        if (!code.isAsync) { execute(f); return null }
        val cap = realm.newPromiseCapability()
        asyncStep(f, cap, 0, Undefined, first = true)
        return cap.promise as JSObject
    }

    private fun loop(f0: Frame, base: Frame): Any? {
        var f = f0
        currentFrame = f
        var code = f.code.code
        var consts = f.code.consts
        var regs = f.regs
        var pc = f.pc
        var steps = 0
        while (true) {
            if (++steps and 0xFFFF == 0) { interruptCheck?.let { if (it()) { f.pc = pc; throw realm.makeException(realm.errorProto, "Script execution interrupted") } } }
            val op = code[pc++]
            if (OP_PROFILE) OpProfile.count(op)
            when (op) {
                Op.NOP -> {}
                Op.PUSH_UNDEF -> f.push(Undefined)
                Op.PUSH_NULL -> f.push(JSNull)
                Op.PUSH_TRUE -> f.push(true)
                Op.PUSH_FALSE -> f.push(false)
                Op.PUSH_CONST -> f.push(consts[code[pc++]])
                Op.PUSH_INT -> f.push(Dbl.of(code[pc++]))
                Op.PUSH_TDZ -> f.push(TDZ)
                Op.POP -> f.sp--
                Op.DUP -> f.push(f.stack[f.sp - 1])
                Op.DUP2 -> { val a = f.stack[f.sp - 2]; val b = f.stack[f.sp - 1]; f.push(a); f.push(b) }
                Op.SWAP -> { val s = f.stack; val t = s[f.sp - 1]; s[f.sp - 1] = s[f.sp - 2]; s[f.sp - 2] = t }
                Op.OVER -> f.push(f.stack[f.sp - 2])
                Op.LOAD_REG -> { val v = regs[code[pc++]]; f.push(if (v is StrAcc) v.flat() else v) }
                Op.APPEND_REG -> { val r = code[pc++]; val b = f.stack[--f.sp]; f.pc = pc; regs[r] = StrAcc.append(regs[r], b) }
                Op.STORE_REG -> regs[code[pc++]] = f.stack[--f.sp]
                Op.LOAD_REG_TDZ -> { val v = regs[code[pc++]]; val k = code[pc++]; if (v === TDZ) { f.pc = pc; throw tdzError(consts[k]) }; f.push(if (v is StrAcc) v.flat() else v) }
                Op.LOAD_SCOPE -> { var s = f.scope!!; var h = code[pc++]; while (h-- > 0) s = s.parent!!; val v = s.slots[code[pc++]]; f.push(v) }
                Op.STORE_SCOPE -> { var s = f.scope!!; var h = code[pc++]; while (h-- > 0) s = s.parent!!; s.slots[code[pc++]] = f.stack[--f.sp] }
                Op.LOAD_GLOBAL -> { f.pc = pc + 1; f.push(realm.getGlobal(consts[code[pc++]] as String, false)) }
                Op.STORE_GLOBAL -> { val name = consts[code[pc++]] as String; val strict = code[pc++] == 1; f.pc = pc; realm.setGlobal(name, f.stack[--f.sp], strict) }
                Op.PUSH_SCOPE -> { f.scope = scopeFor(consts[code[pc++]] as ScopeInfo, f.scope); f.scopeDepth++ }
                Op.POP_SCOPE -> { f.scope = f.scope!!.parent; f.scopeDepth-- }
                Op.COPY_SCOPE -> f.scope = f.scope!!.copy()
                Op.GET_PROP -> { val key = consts[code[pc]]; val ic = code[pc + 1]; pc += 2; val o = f.stack[f.sp - 1]; f.pc = pc; f.stack[f.sp - 1] = getPropIC(o, key!!, f.code, ic) }
                Op.GET_METHOD -> { val key = consts[code[pc]]; val ic = code[pc + 1]; pc += 2; val o = f.stack[f.sp - 1]; f.pc = pc; f.stack[f.sp - 1] = getPropIC(o, key!!, f.code, ic); f.push(o) }
                Op.ARG_RUN -> { val i = code[pc]; val r = code[pc + 1]; var n = minOf(code[pc + 2], f.argc - i); val a = f.args; while (--n >= 0) regs[r + n] = a[i + n]; pc += 3 }
                Op.LOAD_REG2 -> { val a = StrAcc.rv(regs[code[pc]]); val b = StrAcc.rv(regs[code[pc + 1]]); pc += 2; f.push(a); f.push(b) }
                Op.GET_PROP_REG -> { val o = StrAcc.rv(regs[code[pc]]); val key = consts[code[pc + 1]]; val ic = code[pc + 2]; pc += 3; f.pc = pc; f.push(getPropIC(o, key!!, f.code, ic)) }
                Op.GET_METHOD_REG -> { val o = StrAcc.rv(regs[code[pc]]); val key = consts[code[pc + 1]]; val ic = code[pc + 2]; pc += 3; f.pc = pc; f.push(getPropIC(o, key!!, f.code, ic)); f.push(o) }
                Op.GET_ELEM_REG_I -> { val o = StrAcc.rv(regs[code[pc]]); val i = code[pc + 1]; pc += 2; f.pc = pc; f.push(getElemI(o, i)) }
                Op.JSEQ_T -> { val b = f.stack[--f.sp]; val a = f.stack[--f.sp]; val t = code[pc++]; if (JS.strictEquals(a, b)) { if (t < pc) tick(); pc = t } }
                Op.STORE_REG_KEEP -> regs[code[pc++]] = f.stack[f.sp - 1]
                Op.JLT_F -> { val b = f.stack[--f.sp]; val a = f.stack[--f.sp]; val t = code[pc++]; if (!lt(a, b, f, pc)) pc = t }
                Op.JGT_F -> { val b = f.stack[--f.sp]; val a = f.stack[--f.sp]; val t = code[pc++]; if (!gt(a, b, f, pc)) pc = t }
                Op.JLE_F -> { val b = f.stack[--f.sp]; val a = f.stack[--f.sp]; val t = code[pc++]; if (!le(a, b, f, pc)) pc = t }
                Op.JGE_F -> { val b = f.stack[--f.sp]; val a = f.stack[--f.sp]; val t = code[pc++]; if (!ge(a, b, f, pc)) pc = t }
                Op.JSEQ_F -> { val b = f.stack[--f.sp]; val a = f.stack[--f.sp]; val t = code[pc++]; if (!JS.strictEquals(a, b)) pc = t }
                Op.JSNE_F -> { val b = f.stack[--f.sp]; val a = f.stack[--f.sp]; val t = code[pc++]; if (JS.strictEquals(a, b)) pc = t }
                Op.GET_LENGTH -> { val o = f.stack[f.sp - 1]; val key = consts[code[pc]]; pc += 2; f.pc = pc; f.stack[f.sp - 1] = getLength(o, key!!) }
                Op.SET_PROP -> { val key = consts[code[pc]]; val strict = code[pc + 1] == 1; val ic = code[pc + 2]; pc += 3; val v = f.stack[--f.sp]; val o = f.stack[f.sp - 1]; f.pc = pc; setPropIC(o, key!!, v, strict, f.code, ic); f.stack[f.sp - 1] = v }
                Op.GET_ELEM -> { val k = f.stack[--f.sp]; val o = f.stack[f.sp - 1]; f.pc = pc; f.stack[f.sp - 1] = getElem(o, k) }
                Op.SET_ELEM -> { val strict = code[pc++] == 1; val v = f.stack[--f.sp]; val k = f.stack[--f.sp]; val o = f.stack[f.sp - 1]; f.pc = pc; setElem(o, k, v, strict); f.stack[f.sp - 1] = v }
                Op.CALL -> {
                    val argc = code[pc++]
                    f.pc = pc
                    val nf = call(f, argc)
                    if (nf !== f) { f = nf; currentFrame = f; code = f.code.code; consts = f.code.consts; regs = f.regs; pc = 0 }
                }
                Op.CALL_ARRAY -> {
                    f.pc = pc
                    val nf = callArray(f)
                    if (nf !== f) { f = nf; currentFrame = f; code = f.code.code; consts = f.code.consts; regs = f.regs; pc = 0 }
                }
                Op.NEW -> {
                    val argc = code[pc++]
                    f.pc = pc
                    val nf = construct(f, argc)
                    if (nf !== f) { f = nf; currentFrame = f; code = f.code.code; consts = f.code.consts; regs = f.regs; pc = 0 }
                }
                Op.NEW_ARRAY -> {
                    f.pc = pc
                    val nf = constructArray(f)
                    if (nf !== f) { f = nf; currentFrame = f; code = f.code.code; consts = f.code.consts; regs = f.regs; pc = 0 }
                }
                Op.SUPER_CALL, Op.SUPER_CALL_ARRAY -> {
                    val argc = if (op == Op.SUPER_CALL) code[pc++] else -1
                    f.pc = pc
                    val nf = superCall(f, argc)
                    if (nf !== f) { f = nf; currentFrame = f; code = f.code.code; consts = f.code.consts; regs = f.regs; pc = 0 }
                }
                Op.RETURN -> {
                    var v = f.stack[--f.sp]
                    if (f.isConstruct) v = constructResult(f, v)
                    if (f === base) { f.pc = pc; currentFrame = f.caller; return v }
                    val c = f.caller!!
                    inlineDepth--
                    val done = f
                    f = c; currentFrame = f; code = f.code.code; consts = f.code.consts; regs = f.regs; pc = f.pc
                    release(done)
                    f.push(v)
                }
                Op.RETURN_VIA_FINALLY, Op.END_FINALLY -> {
                    f.pc = pc
                    val v = finallyOp(op, f)   // CONTINUE: go on at f.pc; anything else: return that value from this frame
                    if (v === CONTINUE) pc = f.pc
                    else {
                        if (f === base) { currentFrame = f.caller; return v }
                        val c = f.caller!!; inlineDepth--
                        f = c; currentFrame = f; code = f.code.code; consts = f.code.consts; regs = f.regs; pc = f.pc
                        f.push(v)
                    }
                }
                Op.THROW -> { f.pc = pc; throw JSException(f.stack[--f.sp]) }
                Op.JUMP -> { val t = code[pc]; if (t < pc) tick(); pc = t }
                Op.JUMP_FALSE -> { val t = code[pc++]; if (!JS.toBoolean(f.stack[--f.sp])) pc = t }
                Op.JUMP_TRUE -> { val t = code[pc++]; if (JS.toBoolean(f.stack[--f.sp])) { if (t < pc) tick(); pc = t } }
                Op.JUMP_FALSE_KEEP -> { val t = code[pc++]; if (!JS.toBoolean(f.stack[f.sp - 1])) pc = t }
                Op.JUMP_TRUE_KEEP -> { val t = code[pc++]; if (JS.toBoolean(f.stack[f.sp - 1])) pc = t }
                Op.JUMP_NOT_NULLISH_KEEP -> { val t = code[pc++]; if (!JS.isNullish(f.stack[f.sp - 1])) pc = t }
                Op.LOAD_GLOBAL_THIS -> f.push(realm.global)
                Op.JUMP_NULLISH_CALLEE -> { val t = code[pc++]; if (JS.isNullish(f.stack[f.sp - 2])) { f.sp -= 2; f.push(Undefined); pc = t } }
                Op.JUMP_NULLISH_UNDEF -> { val t = code[pc++]; if (JS.isNullish(f.stack[f.sp - 1])) { f.stack[f.sp - 1] = Undefined; pc = t } }
                Op.JUMP_NOT_UNDEF -> { val t = code[pc++]; if (f.stack[f.sp - 1] !== Undefined) pc = t }
                Op.JUMP_NULLISH -> { val t = code[pc++]; if (JS.isNullish(f.stack[--f.sp])) pc = t }

                Op.ADD -> { val b = f.stack[--f.sp]; val a = f.stack[f.sp - 1]; f.stack[f.sp - 1] = if (a is Double && b is Double) Dbl.arithmetic(a + b) else { f.pc = pc; Ops.add(a, b) } }
                Op.SUB -> { val b = f.stack[--f.sp]; val a = f.stack[f.sp - 1]; f.stack[f.sp - 1] = if (a is Double && b is Double) Dbl.arithmetic(a - b) else { f.pc = pc; Ops.arith(op, a, b) } }
                Op.MUL -> { val b = f.stack[--f.sp]; val a = f.stack[f.sp - 1]; f.stack[f.sp - 1] = if (a is Double && b is Double) a * b else { f.pc = pc; Ops.arith(op, a, b) } }
                Op.DIV -> { val b = f.stack[--f.sp]; val a = f.stack[f.sp - 1]; f.stack[f.sp - 1] = if (a is Double && b is Double) a / b else { f.pc = pc; Ops.arith(op, a, b) } }
                Op.SEQ -> { val b = f.stack[--f.sp]; f.stack[f.sp - 1] = JS.strictEquals(f.stack[f.sp - 1], b) }
                Op.SNE -> { val b = f.stack[--f.sp]; f.stack[f.sp - 1] = !JS.strictEquals(f.stack[f.sp - 1], b) }
                Op.EQ -> { val b = f.stack[--f.sp]; f.pc = pc; f.stack[f.sp - 1] = JS.looseEquals(f.stack[f.sp - 1], b) }
                Op.NE -> { val b = f.stack[--f.sp]; f.pc = pc; f.stack[f.sp - 1] = !JS.looseEquals(f.stack[f.sp - 1], b) }
                Op.LT -> { val b = f.stack[--f.sp]; val a = f.stack[f.sp - 1]; f.stack[f.sp - 1] = lt(a, b, f, pc) }
                Op.GT -> { val b = f.stack[--f.sp]; val a = f.stack[f.sp - 1]; f.stack[f.sp - 1] = gt(a, b, f, pc) }
                Op.LE -> { val b = f.stack[--f.sp]; val a = f.stack[f.sp - 1]; f.stack[f.sp - 1] = le(a, b, f, pc) }
                Op.GE -> { val b = f.stack[--f.sp]; val a = f.stack[f.sp - 1]; f.stack[f.sp - 1] = ge(a, b, f, pc) }
                Op.IN -> { val o = f.stack[--f.sp]; val k = f.stack[f.sp - 1]; f.pc = pc; f.stack[f.sp - 1] = hasIn(o, k) }
                Op.INSTANCEOF -> { val c = f.stack[--f.sp]; val o = f.stack[f.sp - 1]; f.pc = pc; f.stack[f.sp - 1] = realm.instanceOf(o, c) }
                Op.NEG -> { val a = f.stack[f.sp - 1]; f.stack[f.sp - 1] = if (a is Double) -a else { f.pc = pc; unarySlow(Op.NEG, a) } }
                Op.POS -> { val a = f.stack[f.sp - 1]; if (a !is Double) { f.pc = pc; f.stack[f.sp - 1] = JS.toNumber(a) } }
                Op.NOT -> f.stack[f.sp - 1] = !JS.toBoolean(f.stack[f.sp - 1])
                Op.TYPEOF -> f.stack[f.sp - 1] = JS.typeOf(f.stack[f.sp - 1])
                Op.INC -> { val a = f.stack[f.sp - 1]; f.stack[f.sp - 1] = if (a is Double) Dbl.arithmetic(a + 1) else { f.pc = pc; unarySlow(Op.INC, a) } }
                Op.DEC -> { val a = f.stack[f.sp - 1]; f.stack[f.sp - 1] = if (a is Double) Dbl.arithmetic(a - 1) else { f.pc = pc; unarySlow(Op.DEC, a) } }
                Op.TO_NUMERIC -> { val a = f.stack[f.sp - 1]; if (a !is Double) { f.pc = pc; f.stack[f.sp - 1] = JS.toNumeric(a) } }

                Op.OBJECT -> f.push(JSObject(realm.objectProto, realm.emptyShape))
                Op.ARRAY -> f.push(JSArray(realm.arrayProto, code[pc++]))
                Op.ARRAY_CONST -> f.push(arrayConst(consts[code[pc++]]))
                Op.GET_ELEM_I -> { val o = f.stack[f.sp - 1]; f.pc = pc + 1; f.stack[f.sp - 1] = getElemI(o, code[pc++]) }
                Op.BAND_I, Op.BOR_I, Op.BXOR_I, Op.SHL_I, Op.SHR_I, Op.USHR_I, Op.ADD_I, Op.SUB_I, Op.MOD_I -> { f.pc = pc + 1; binI(op, f, code[pc++]) }
                Op.BAND, Op.BOR, Op.BXOR, Op.SHL, Op.SHR, Op.USHR -> { f.pc = pc; bitop(op, f) }
                Op.ARRAY_N -> f.push(arrayN(f, code[pc++]))
                Op.ARRAY_PUSH -> { val v = f.stack[--f.sp]; (f.stack[f.sp - 1] as JSArray).dense.add(v) }
                Op.DEFINE_PROP -> { val k = consts[code[pc]]!!; val ic = code[pc + 1]; pc += 2; val v = f.stack[--f.sp]; f.pc = pc; defineIC(f.stack[f.sp - 1] as JSObject, k, v, f.code, ic) }
                Op.CLOSURE -> {
                    val c = consts[code[pc++]] as FunctionCode
                    f.push(realm.makeClosure(c, f.scope))
                }
                Op.GET_ITER -> { val o = f.stack[f.sp - 1]; f.pc = pc; f.stack[f.sp - 1] = getIterator(o, f) }
                Op.ITER_STEP -> {
                    val t = code[pc++]
                    val rec = f.stack[f.sp - 1] as IterRecord
                    f.pc = pc
                    val v = iterStep(rec)
                    if (v === Hole) pc = t else f.push(v)
                }
                Op.FOR_IN_NEXT -> { val tgt = code[pc++]; val k = forInNext(f.stack[f.sp - 1] as ForInIter); if (k == null) pc = tgt else f.push(k) }
                Op.TRY_PUSH -> { val c = code[pc++]; val fin = code[pc++]; (f.handlers ?: ArrayList<Handler>().also { f.handlers = it }).add(Handler(0, c, fin, f.sp, f.scope, f.scopeDepth)) }
                Op.TRY_POP -> { val hs = f.handlers!!; hs.removeAt(hs.size - 1) }
                Op.GEN_START -> { f.pc = pc; return Suspended(Undefined, false) }
                Op.YIELD -> { val v = f.stack[--f.sp]; f.pc = pc; return Suspended(v, false) }
                Op.AWAIT -> { val v = f.stack[--f.sp]; f.pc = pc; return Suspended(v, true) }
                Op.YIELD_DELEGATE -> {
                    // first entry: value is the iterable
                    val iterable = f.stack[--f.sp]
                    f.pc = pc
                    f.delegate = if (isAsyncGeneratorFrame(f)) getAsyncIterator(iterable) else getIteratorObject(iterable)
                    val r = delegateStep(f, Undefined, 0)
                    if (r is Suspended) return r
                    f.push(r)
                }
                Op.LOAD_ARG -> { val i = code[pc++]; f.push(if (i < f.argc) f.args[i] else Undefined) }
                Op.LOAD_THIS_RAW -> f.push(f.thisVal)
                Op.TO_PROPKEY_ELEM -> { val v = f.stack[f.sp - 1]; if (v !is Double && v !is String && v !is JSSymbol) { f.pc = pc; f.stack[f.sp - 1] = JS.toPropertyKey(v) } }
                Op.TO_PROPKEY -> { val v = f.stack[f.sp - 1]; if (v !is String && v !is JSSymbol) { f.pc = pc; f.stack[f.sp - 1] = JS.toPropertyKey(v) } }
                else -> pc = coldOp(op, f, pc)
            }
        }
    }

    // ================================================================== helpers
    /**
     * The CALL op, outside [loop] so the hot method stays small. Stack: fn, this, argc arguments. A closure gets a pooled frame whose argument
     * buffer is filled straight from this frame's operand stack (no array per call) and is returned to run; anything else is called here and
     * its result pushed (returns [f]).
     */
    private fun hasIn(o: Any?, k: Any?): Boolean {
        if (o !is JSObject) throw realm.typeError("Cannot use 'in' operator to search for '${JS.toStringSafe(k)}' in ${JS.toStringSafe(o)}")
        return o.hasProperty(JS.toPropertyKey(k))
    }

    /** `.length`: arrays and strings answer directly. */
    private fun getLength(o: Any?, key: Any): Any? {
        if (o is JSArray && o.sparseLength < 0) return Dbl.of(o.dense.size)
        if (o is String) return Dbl.of(o.length)
        return getProp(o, key)
    }

    private fun forInNext(it: ForInIter): String? {
        while (it.i < it.keys.size) { val k = it.keys[it.i++]; if (it.obj != null && it.obj.hasProperty(k)) return k }
        return null
    }

    /** CALL_ARRAY (a call with spread arguments): like [call], with the arguments in an array on the stack. */
    private fun callArray(f: Frame): Frame {
        val args = arrayFromList(f.stack[--f.sp])
        val thisV = f.stack[--f.sp]; val fn = f.stack[--f.sp]
        if (fn is Closure && fn.realm === realm && !fn.code.isGenerator && !fn.code.isAsync && !fn.code.isClassConstructor && inlineDepth < MAX_INLINE) {
            val nf = newFrame(fn, thisV, args, Undefined, reuse = true)
            nf.caller = f; inlineDepth++; tick()
            return nf
        }
        f.push(if (fn is JSObject && fn.isCallable) callValue(fn, thisV, args) else throw notCallable(f, fn, "a function"))
        return f
    }

    private fun constructArray(f: Frame): Frame {
        val args = arrayFromList(f.stack[--f.sp])
        val ctor = f.stack[--f.sp]
        if (!JS.isConstructor(ctor)) throw notCallable(f, ctor, "a constructor")
        if (ctor is Closure && ctor.realm === realm && inlineDepth < MAX_INLINE) {
            val nf = newConstructFrame(ctor, args, ctor)
            nf.caller = f; inlineDepth++; tick()
            return nf
        }
        f.push(realm.construct(ctor as JSObject, args, ctor))
        return f
    }

    /** The NEW op, like [call]: a closure constructor gets a pooled frame with its arguments copied straight from the operand stack. */
    private fun construct(f: Frame, argc: Int): Frame {
        val stack = f.stack; val base = f.sp - argc
        val ctor = stack[base - 1]
        if (ctor is Closure && ctor.realm === realm && inlineDepth < MAX_INLINE && ctor.code.canConstruct(ctor)) {
            val nf = takeFrame(ctor)
            var buf = nf.argBuf
            if (buf.size < argc) { buf = arrayOfNulls(if (argc < 4) 4 else argc); nf.argBuf = buf }
            System.arraycopy(stack, base, buf, 0, argc)
            nf.args = buf; nf.argc = argc
            nf.newTarget = ctor; nf.isConstruct = true
            nf.thisVal = if (ctor.code.derived) TDZ else realm.ordinaryCreateFromConstructor(ctor, realm.objectProto)
            f.sp = base - 1
            nf.caller = f; inlineDepth++; tick()
            return nf
        }
        val args = arrayOfNulls<Any?>(argc); System.arraycopy(stack, base, args, 0, argc)
        f.sp = base - 1
        if (!JS.isConstructor(ctor)) throw notCallable(f, ctor, "a constructor")
        f.push(realm.construct(ctor as JSObject, args, ctor))
        return f
    }

    private fun unarySlow(op: Int, a: Any?): Any? {
        val n = JS.toNumeric(a)
        return when (op) {
            Op.NEG -> if (n is BigInteger) n.negate() else -(n as Double)
            Op.INC -> if (n is BigInteger) n.add(BigInteger.ONE) else (n as Double) + 1
            else -> if (n is BigInteger) n.subtract(BigInteger.ONE) else (n as Double) - 1
        }
    }

    /** SUPER_CALL: enters the parent constructor's frame (returned) or, for a native parent, constructs and pushes the result on [f] (returned). */
    private fun superCall(f: Frame, argc: Int): Frame {
        val args: Array<Any?>
        if (argc >= 0) { args = arrayOfNulls(argc); for (i in argc - 1 downTo 0) args[i] = f.stack[--f.sp] } else args = arrayFromList(f.stack[--f.sp])
        val active = ctorFrame(f).fn ?: throw realm.syntaxError("'super' keyword unexpected here")
        val parent = active.getProto()
        if (parent == null || !parent.isConstructor) throw realm.typeError("Super constructor ${JS.toStringSafe(parent)} of anonymous class is not a constructor")
        val nt = ctorFrame(f).newTarget as? JSObject ?: throw realm.syntaxError("'super' keyword unexpected here")
        if (parent is Closure && parent.realm === realm && inlineDepth < MAX_INLINE) {
            val nf = newConstructFrame(parent, args, nt)
            nf.caller = f; inlineDepth++; tick()
            return nf
        }
        f.push(realm.construct(parent, args, nt))
        return f
    }

    /** The top [n] values of [f]'s stack become a new array (they are popped). */
    private fun arrayN(f: Frame, n: Int): JSArray {
        val a = JSArray(realm.arrayProto, n); val d = a.dense; val s = f.stack
        var i = f.sp - n
        while (i < f.sp) d.add(s[i++])
        f.sp -= n
        return a
    }
    private fun arrayConst(t: Any?): JSArray {
        @Suppress("UNCHECKED_CAST") val src = t as Array<Any?>
        val a = JSArray(realm.arrayProto, src.size); val d = a.dense
        for (x in src) d.add(x)
        return a
    }
    private fun getElemI(o: Any?, i: Int): Any? {
        if (o is JSArray && i >= 0 && o.sparseLength < 0 && i < o.dense.size) { val v = o.dense[i]; if (v !== Hole) return v }
        return getElem(o, Dbl.of(i))
    }
    /** The operators with an integer constant on the right, on the top of [f]'s stack: a number on the left stays a number, anything else takes the general path. */
    private fun binI(op: Int, f: Frame, i: Int) {
        val s = f.stack; val k = f.sp - 1; val a = s[k]
        s[k] = if (a is Double) when (op) {
            Op.BAND_I -> Dbl.of(JS.toInt32(a) and i)
            Op.BOR_I -> Dbl.of(JS.toInt32(a) or i)
            Op.BXOR_I -> Dbl.of(JS.toInt32(a) xor i)
            Op.SHL_I -> Dbl.of(JS.toInt32(a) shl (i and 31))
            Op.SHR_I -> Dbl.of(JS.toInt32(a) shr (i and 31))
            Op.USHR_I -> { val r = (JS.toInt32(a).toLong() and 0xFFFFFFFFL) ushr (i and 31); if (r <= 1023L) Dbl.of(r.toInt()) else r.toDouble() }
            Op.ADD_I -> Dbl.arithmetic(a + i)
            Op.SUB_I -> Dbl.arithmetic(a - i)
            else -> Ops.arith(Op.MOD, a, Dbl.of(i))
        } else when (op) {
            Op.BAND_I -> Ops.arith(Op.BAND, a, Dbl.of(i)); Op.BOR_I -> Ops.arith(Op.BOR, a, Dbl.of(i)); Op.BXOR_I -> Ops.arith(Op.BXOR, a, Dbl.of(i))
            Op.SHL_I -> Ops.arith(Op.SHL, a, Dbl.of(i)); Op.SHR_I -> Ops.arith(Op.SHR, a, Dbl.of(i)); Op.USHR_I -> Ops.arith(Op.USHR, a, Dbl.of(i))
            Op.ADD_I -> Ops.add(a, Dbl.of(i)); Op.SUB_I -> Ops.arith(Op.SUB, a, Dbl.of(i))
            else -> Ops.arith(Op.MOD, a, Dbl.of(i))
        }
    }
    /** BAND, BOR, BXOR, SHL, SHR and USHR on the top two values of [f]'s stack. */
    private fun bitop(op: Int, f: Frame) {
        val s = f.stack; val b = s[--f.sp]; val k = f.sp - 1; val a = s[k]
        s[k] = if (a is Double && b is Double) {
            val x = JS.toInt32(a); val y = JS.toInt32(b)
            when (op) {
                Op.BAND -> Dbl.of(x and y)
                Op.BOR -> Dbl.of(x or y)
                Op.BXOR -> Dbl.of(x xor y)
                Op.SHL -> Dbl.of(x shl (y and 31))
                Op.SHR -> Dbl.of(x shr (y and 31))
                else -> { val r = (x.toLong() and 0xFFFFFFFFL) ushr (y and 31); if (r <= 1023L) Dbl.of(r.toInt()) else r.toDouble() }
            }
        } else Ops.arith(op, a, b)
    }

    private fun lt(a: Any?, b: Any?, f: Frame, pc: Int): Boolean = if (a is Double && b is Double) a < b else cmpSlow(Op.LT, a, b, f, pc)
    private fun gt(a: Any?, b: Any?, f: Frame, pc: Int): Boolean = if (a is Double && b is Double) a > b else cmpSlow(Op.GT, a, b, f, pc)
    private fun le(a: Any?, b: Any?, f: Frame, pc: Int): Boolean = if (a is Double && b is Double) a <= b else cmpSlow(Op.LE, a, b, f, pc)
    private fun ge(a: Any?, b: Any?, f: Frame, pc: Int): Boolean = if (a is Double && b is Double) a >= b else cmpSlow(Op.GE, a, b, f, pc)

    /** The relational ops on anything but two numbers (the same answers as the LT, GT, LE and GE ops give). */
    private fun cmpSlow(op: Int, a: Any?, b: Any?, f: Frame, pc: Int): Boolean {
        f.pc = pc
        return when (op) { Op.LT -> Ops.compare(a, b, true) == 1; Op.GT -> Ops.compare(b, a, false) == 1; Op.LE -> Ops.compare(b, a, false) == 0; else -> Ops.compare(a, b, true) == 0 }
    }

    private fun call(f: Frame, argc: Int): Frame {
        val stack = f.stack; val base = f.sp - argc
        val fn = stack[base - 2]; val thisV = stack[base - 1]
        if (fn is Closure && fn.realm === realm && !fn.code.isGenerator && !fn.code.isAsync && !fn.code.isClassConstructor && inlineDepth < MAX_INLINE) {
            val nf = takeFrame(fn)
            var buf = nf.argBuf
            if (buf.size < argc) { buf = arrayOfNulls(if (argc < 4) 4 else argc); nf.argBuf = buf }
            System.arraycopy(stack, base, buf, 0, argc)
            nf.args = buf; nf.argc = argc
            nf.thisVal = if (fn.code.strict || fn.code.isArrow) thisV else sloppyThis(thisV)
            f.sp = base - 2
            nf.caller = f; inlineDepth++; tick()
            return nf
        }
        val args = arrayOfNulls<Any?>(argc); System.arraycopy(stack, base, args, 0, argc)
        f.sp = base - 2
        if (OP_PROFILE) { if (fn is NativeFunction) { OpProfile.calls[1]++; OpProfile.natives.merge(fn.debugName(), 1L, Long::plus) } else if (fn is BoundFunction) OpProfile.calls[2]++ else OpProfile.calls[3]++ }
        f.push(if (fn is JSObject && fn.isCallable) callValue(fn, thisV, args) else throw notCallable(f, fn, "a function"))
        return f
    }

    private fun ctorFrame(f: Frame): Frame {
        var x: Frame? = f
        // arrow functions inside constructors refer to the constructor's frame via caller chain only when inlined; best effort
        while (x != null && x.code.isArrow) x = x.caller
        return x ?: f
    }

    private fun constructResult(f: Frame, v: Any?): Any? {
        if (v is JSObject) return v
        if (f.code.derived) {
            if (v !== Undefined) throw realm.typeError("Derived constructors may only return object or undefined")
            if (f.thisVal === TDZ) throw realm.referenceError("Must call super constructor in derived class before accessing 'this' or returning from derived constructor")
        }
        return f.thisVal
    }

    private fun tdzError(name: Any?) = if (name == "this") realm.referenceError("Must call super constructor in derived class before accessing 'this' or returning from derived constructor") else realm.referenceError("Cannot access '${name}' before initialization")

    /** Rarely-executed opcodes, kept out of [loop] so the hot interpreter method stays small enough for the JIT. Returns the new pc. */
    private fun coldOp(op: Int, f: Frame, pc0: Int): Int {
        if (OP_PROFILE) OpProfile.cold++
        var pc = pc0
        val code = f.code.code
        val consts = f.code.consts
        val regs = f.regs
        when (op) {
                Op.SWITCH_TABLE -> { val t = consts[code[pc++]] as SwitchTable; pc = t.target(f.stack[--f.sp]) }
                Op.ROT3 -> { val s = f.stack; val c = s[f.sp - 1]; s[f.sp - 1] = s[f.sp - 2]; s[f.sp - 2] = s[f.sp - 3]; s[f.sp - 3] = c }
                Op.ROT4 -> { val s = f.stack; val d = s[f.sp - 1]; s[f.sp - 1] = s[f.sp - 2]; s[f.sp - 2] = s[f.sp - 3]; s[f.sp - 3] = s[f.sp - 4]; s[f.sp - 4] = d }
                Op.CHECK_REG_TDZ -> { val v = regs[code[pc++]]; val k = code[pc++]; if (v === TDZ) { f.pc = pc; throw tdzError(consts[k]) } }
                Op.LOAD_SCOPE_TDZ -> { var s = f.scope!!; var h = code[pc++]; while (h-- > 0) s = s.parent!!; val v = s.slots[code[pc++]]; val k = code[pc++]; if (v === TDZ) { f.pc = pc; throw tdzError(consts[k]) }; f.push(v) }
                Op.CHECK_SCOPE_TDZ -> { var s = f.scope!!; var h = code[pc++]; while (h-- > 0) s = s.parent!!; val v = s.slots[code[pc++]]; val k = code[pc++]; if (v === TDZ) { f.pc = pc; throw tdzError(consts[k]) } }
                Op.LOAD_GLOBAL_TYPEOF -> { f.pc = pc + 1; f.push(realm.getGlobal(consts[code[pc++]] as String, true)) }
                Op.DECLARE_GLOBAL_VAR -> realm.declareGlobalVar(consts[code[pc++]] as String)
                Op.DECLARE_GLOBAL_FUNC -> realm.declareGlobalFunction(consts[code[pc++]] as String, f.stack[--f.sp])
                Op.DECLARE_GLOBAL_LEX -> { val n = consts[code[pc++]] as String; val isConst = code[pc++] == 1; f.pc = pc; realm.declareGlobalLex(n, isConst) }
                Op.INIT_GLOBAL_LEX -> realm.initGlobalLex(consts[code[pc++]] as String, f.stack[--f.sp])
                Op.LOAD_NAME, Op.LOAD_NAME_TYPEOF -> { val n = consts[code[pc++]] as String; f.pc = pc; f.push(loadName(f.scope, n, op == Op.LOAD_NAME_TYPEOF, null)) }
                Op.LOAD_NAME_CALLEE -> { val n = consts[code[pc++]] as String; f.pc = pc; val thisBox = arrayOfNulls<Any?>(1); val v = loadName(f.scope, n, false, thisBox); f.push(v); f.push(thisBox[0] ?: Undefined) }
                Op.STORE_NAME, Op.INIT_NAME -> { val n = consts[code[pc++]] as String; val strict = code[pc++] == 1; f.pc = pc; storeName(f.scope, n, f.stack[--f.sp], strict, op == Op.INIT_NAME) }
                Op.DELETE_NAME -> { val n = consts[code[pc++]] as String; f.push(deleteName(f.scope, n)) }
                Op.DECLARE_NAME_VAR -> declareNameVar(f.scope, consts[code[pc++]] as String)
                Op.PUSH_WITH -> { val o = f.stack[--f.sp]; f.pc = pc; f.scope = WithScope(f.scope, JS.toObject(o)); f.scopeDepth++ }

                Op.DELETE_PROP -> { val key = consts[code[pc++]]!!; val strict = code[pc++] == 1; val o = f.stack[f.sp - 1]; f.pc = pc; f.stack[f.sp - 1] = deleteProp(o, key, strict) }
                Op.DELETE_ELEM -> { val strict = code[pc++] == 1; val k = f.stack[--f.sp]; val o = f.stack[f.sp - 1]; f.pc = pc; f.stack[f.sp - 1] = deleteProp(o, JS.toPropertyKey(k), strict) }
                Op.GET_SUPER, Op.GET_SUPER_ELEM -> {
                    val key: Any = if (op == Op.GET_SUPER) consts[code[pc++]]!! else JS.toPropertyKey(f.stack[--f.sp])
                    val thisV = f.stack[--f.sp]; val home = f.stack[--f.sp]
                    f.pc = pc
                    val sp = (home as? JSObject)?.getProto()
                    f.push(if (sp == null) Undefined else sp.get(key, thisV))
                }
                Op.SET_SUPER, Op.SET_SUPER_ELEM -> {
                    val v = f.stack[--f.sp]
                    val key: Any = if (op == Op.SET_SUPER) consts[code[pc++]]!! else JS.toPropertyKey(f.stack[--f.sp])
                    val thisV = f.stack[--f.sp]; val home = f.stack[--f.sp]
                    f.pc = pc
                    val sp = (home as? JSObject)?.getProto()
                    if (sp != null && !sp.set(key, v, thisV)) throw realm.typeError("Cannot assign to read only property '${JS.toStringSafe(key)}'")
                    f.push(v)
                }
                Op.GET_PRIVATE -> { val key = f.stack[--f.sp] as PrivateKey; val o = f.stack[f.sp - 1]; f.pc = pc; f.stack[f.sp - 1] = getPrivate(o, key) }
                Op.SET_PRIVATE -> { val v = f.stack[--f.sp]; val key = f.stack[--f.sp] as PrivateKey; val o = f.stack[f.sp - 1]; f.pc = pc; setPrivate(o, key, v); f.stack[f.sp - 1] = v }
                Op.HAS_PRIVATE -> { val o = f.stack[--f.sp]; val key = f.stack[--f.sp] as PrivateKey; f.pc = pc; if (o !is JSObject) throw realm.typeError("Cannot use 'in' operator to search for '#${key.name}' in ${JS.toStringSafe(o)}"); f.push(o.privates?.containsKey(key) == true) }
                Op.NEW_PRIVATE_NAME -> f.push(PrivateKey(consts[code[pc++]] as String))

                Op.CALL_EVAL -> {
                    val argc = code[pc++]; val info = consts[code[pc++]] as ScopeInfo; val strict = code[pc++] == 1
                    val args = arrayOfNulls<Any?>(argc); for (i in argc - 1 downTo 0) args[i] = f.stack[--f.sp]
                    val thisV = f.stack[--f.sp]; val fn = f.stack[--f.sp]
                    f.pc = pc
                    if (fn === realm.evalFn) {
                        val src = args.getOrNull(0).let { if (it is JSObject && ((it.get("constructor", it) as? JSObject)?.get("name", it) == "TrustedScript")) JS.toStringSafe(it) else it }   // Trusted Types
                        f.push(if (src !is String) (src ?: Undefined) else directEval(src, f, info, strict))
                    } else f.push(callValue(fn, thisV, args))
                }
                Op.THROW_REF -> { f.pc = pc; throw realm.referenceError(consts[code[pc++]] as String) }
                Op.THROW_TYPE -> { f.pc = pc; throw realm.typeError(consts[code[pc++]] as String) }
                Op.THROW_CONST -> { f.pc = pc; throw realm.typeError("Assignment to constant variable.") }
                Op.MOD, Op.EXP -> { val b = f.stack[--f.sp]; val a = f.stack[f.sp - 1]; f.pc = pc; f.stack[f.sp - 1] = Ops.arith(op, a, b) }
                Op.BNOT -> { val a = f.stack[f.sp - 1]; f.pc = pc; val n = JS.toNumeric(a); f.stack[f.sp - 1] = if (n is BigInteger) n.not() else JS.toInt32(n as Double).inv().toDouble() }
                Op.ARRAY_HOLE -> (f.stack[f.sp - 1] as JSArray).dense.add(Hole)
                Op.ARRAY_SPREAD -> { val it = f.stack[--f.sp]; f.pc = pc; val arr = f.stack[f.sp - 1] as JSArray; iterate(it, f) { v -> arr.dense.add(v); true } }
                Op.DEFINE_ELEM -> { val v = f.stack[--f.sp]; val k = f.stack[--f.sp]; f.pc = pc; val o = f.stack[f.sp - 1] as JSObject; if (v is Closure && v.code.name.isEmpty() && (v.getOwnData("name") as? String).isNullOrEmpty()) setFnName(v, k!!); o.defineOwnProperty(JS.toPropertyKey(k), Desc(v, writable = true, enumerable = true, configurable = true)) }
                Op.DEFINE_GETTER, Op.DEFINE_SETTER, Op.DEFINE_METHOD -> {
                    val enumerable = code[pc++] == 1
                    val fn = f.stack[--f.sp]; val k = JS.toPropertyKey(f.stack[--f.sp]); val o = f.stack[f.sp - 1] as JSObject
                    f.pc = pc
                    if (fn is Closure) { fn.homeObject = o; setFnName(fn, k, when (op) { Op.DEFINE_GETTER -> "get"; Op.DEFINE_SETTER -> "set"; else -> null }) }
                    when (op) {
                        Op.DEFINE_GETTER -> { val ex = o.getOwnProperty(k); o.defineOwnProperty(k, Desc(get = fn, set = if (ex != null && ex.isAccessor) null else Undefined, enumerable = enumerable, configurable = true)) }
                        Op.DEFINE_SETTER -> { val ex = o.getOwnProperty(k); o.defineOwnProperty(k, Desc(set = fn, get = if (ex != null && ex.isAccessor) null else Undefined, enumerable = enumerable, configurable = true)) }
                        else -> o.defineOwnProperty(k, Desc(fn, writable = true, enumerable = enumerable, configurable = true))
                    }
                }
                Op.OBJECT_SPREAD -> { val src = f.stack[--f.sp]; f.pc = pc; copyDataProps(f.stack[f.sp - 1] as JSObject, src, emptySet()) }
                Op.SET_PROTO_LIT -> { val v = f.stack[--f.sp]; val o = f.stack[f.sp - 1] as JSObject; if (v is JSObject) o.setProto(v) else if (v === JSNull) o.setProto(null) }
                Op.SET_FUNC_NAME -> { val n = consts[code[pc++]] as String; val fn = f.stack[f.sp - 1]; if (fn is JSFunctionBase) setFnName(fn, n) }
                Op.CLASS_INIT -> { val name = consts[code[pc++]] as String; val ctor = f.stack[--f.sp] as? Closure ?: throw IllegalStateException("CLASS_INIT: no constructor"); val her = f.stack[--f.sp]; f.pc = pc; val proto = classInit(ctor, her, name); f.push(ctor); f.push(proto) }
                Op.DEFINE_CLASS_METHOD, Op.DEFINE_CLASS_GETTER, Op.DEFINE_CLASS_SETTER -> {
                    val fn = f.stack[--f.sp]; val k = JS.toPropertyKey(f.stack[--f.sp]); val o = f.stack[f.sp - 1] as JSObject
                    f.pc = pc
                    if (fn is Closure) { fn.homeObject = o; setFnName(fn, k, when (op) { Op.DEFINE_CLASS_GETTER -> "get"; Op.DEFINE_CLASS_SETTER -> "set"; else -> null }) }
                    when (op) {
                        Op.DEFINE_CLASS_GETTER -> { val ex = o.getOwnProperty(k); o.defineOwnProperty(k, Desc(get = fn, set = if (ex != null && ex.isAccessor) null else Undefined, enumerable = false, configurable = true)) }
                        Op.DEFINE_CLASS_SETTER -> { val ex = o.getOwnProperty(k); o.defineOwnProperty(k, Desc(set = fn, get = if (ex != null && ex.isAccessor) null else Undefined, enumerable = false, configurable = true)) }
                        else -> o.defineOwnProperty(k, Desc(fn, writable = true, enumerable = false, configurable = true))
                    }
                }
                Op.ADD_FIELD -> {
                    val init = f.stack[--f.sp]; val key = f.stack[--f.sp]; val ctor = f.stack[f.sp - 1] as? Closure ?: throw IllegalStateException("ADD_FIELD: no class constructor on the stack")
                    if (init is Closure) { init.homeObject = ctor.getOwnData("prototype") as? JSObject }
                    val k: Any = if (key is PrivateKey) key else JS.toPropertyKey(key)
                    (ctor.fields ?: ArrayList<FieldDef>().also { ctor.fields = it }).add(FieldDef(k, init, key is PrivateKey))
                }
                Op.ADD_PRIVATE_METHOD -> {
                    val kind = code[pc++]
                    val fn = f.stack[--f.sp]; val key = f.stack[--f.sp] as PrivateKey
                    // stack: ctor, proto, proto (the compiler DUPs the method's home object), key and fn already popped
                    val ctor = f.stack[f.sp - 3] as? Closure ?: throw IllegalStateException("ADD_PRIVATE_METHOD: no class constructor on the stack")
                    if (fn is Closure) { fn.homeObject = f.stack[f.sp - 1] as JSObject; setFnName(fn, "#" + key.name, if (kind == 1) "get" else if (kind == 2) "set" else null) }
                    (ctor.privateMethods ?: ArrayList<PrivMethod>().also { ctor.privateMethods = it }).add(PrivMethod(key, fn, kind))
                }
                Op.DEFINE_PRIVATE_METHOD, Op.DEFINE_PRIVATE_GETTER, Op.DEFINE_PRIVATE_SETTER -> {
                    val fn = f.stack[--f.sp]; val key = f.stack[--f.sp] as PrivateKey; val o = f.stack[f.sp - 1] as JSObject
                    if (fn is Closure) { fn.homeObject = o; setFnName(fn, "#" + key.name) }
                    installPrivate(o, PrivMethod(key, fn, when (op) { Op.DEFINE_PRIVATE_GETTER -> 1; Op.DEFINE_PRIVATE_SETTER -> 2; else -> 0 }))
                }
                Op.CALL_STATIC_INIT -> {
                    val mode = code[pc++]
                    f.pc = pc
                    if (mode == 0) { val fn = f.stack[--f.sp]; val ctor = f.stack[f.sp - 1]; if (fn is Closure) fn.homeObject = ctor as JSObject; callValue(fn, ctor, NO_ARGS) }
                    else {
                        val init = f.stack[--f.sp]; val key = f.stack[--f.sp]; val ctor = f.stack[f.sp - 1] as JSObject
                        if (init is Closure) init.homeObject = ctor
                        val v = if (init is JSObject && init.isCallable) callValue(init, ctor, NO_ARGS) else Undefined
                        if (mode == 2) { val m = ctor.privates ?: HashMap<PrivateKey, Prop>().also { ctor.privates = it }; m[key as PrivateKey] = Prop(v, PW) }
                        else { if (v is Closure && (v.getOwnData("name") as? String).isNullOrEmpty()) setFnName(v, key!!); ctor.defineOwnProperty(JS.toPropertyKey(key), Desc(v, writable = true, enumerable = true, configurable = true), true) }
                    }
                }
                Op.INIT_FIELDS -> { f.pc = pc; val cf = ctorFrame(f); initFields(cf.fn, cf.thisVal) }
                Op.BIND_THIS -> { val v = f.stack[--f.sp]; val cf = ctorFrame(f); if (cf.thisVal !== TDZ) throw realm.referenceError("Super constructor may only be called once"); cf.thisVal = v }
                Op.CHECK_THIS_INIT -> {
                    val mode = code[pc++]; val a = code[pc++]; val b = code[pc++]
                    val cur = if (mode == 0) regs[a] else { var s = f.scope!!; var h = a; while (h-- > 0) s = s.parent!!; s.slots[b] }
                    f.pc = pc
                    if (cur !== TDZ) throw realm.referenceError("Super constructor may only be called once")
                    ctorFrame(f).thisVal = f.stack[f.sp - 1]
                }
                Op.TEMPLATE -> { val site = consts[code[pc++]] as TemplateSite; f.push(realm.templateObject(site)) }
                Op.REGEXP -> { val site = consts[code[pc++]] as RegexSite; f.pc = pc; f.push(realm.newRegExp(site.pattern, site.flags)) }

                Op.GET_ASYNC_ITER -> { val o = f.stack[f.sp - 1]; f.pc = pc; f.stack[f.sp - 1] = getAsyncIterator(o) }
                Op.ASYNC_ITER_STEP -> { val rec = f.stack[f.sp - 1] as IterRecord; f.pc = pc; f.push(callValue(rec.next, rec.iterator, NO_ARGS)) }
                Op.AWAIT_RESULT -> {
                    val t = code[pc++]
                    val res = f.stack[--f.sp]
                    f.pc = pc
                    if (res !is JSObject) throw realm.typeError("Iterator result ${JS.toStringSafe(res)} is not an object")
                    if (JS.toBoolean(res.get("done", res))) { (f.stack[f.sp - 1] as IterRecord).done = true; pc = t } else f.push(res.get("value", res))
                }
                Op.ITER_VALUE -> { val rec = f.stack[f.sp - 1] as IterRecord; f.pc = pc; val v = if (rec.done) Hole else iterStep(rec); f.push(if (v === Hole) Undefined else v) }
                Op.ARRAY_FROM_ITER -> { val rec = f.stack[f.sp - 1] as IterRecord; f.pc = pc; val arr = JSArray(realm.arrayProto); while (!rec.done) { val v = iterStep(rec); if (v === Hole) break; arr.dense.add(v) }; f.push(arr) }
                Op.ITER_CLOSE -> { val rec = f.stack[--f.sp] as IterRecord; f.pc = pc; closeIter(rec) }
                Op.ITER_PUSH -> { pc++; (f.handlers ?: ArrayList<Handler>().also { f.handlers = it }).add(Handler(1, -1, -1, f.sp, f.scope, f.scopeDepth)) }
                Op.FOR_IN_INIT -> { val o = f.stack[f.sp - 1]; f.pc = pc; f.stack[f.sp - 1] = forInIter(o) }
                Op.FINALLY_NORMAL -> pendingPush(f, Completion.NONE)
                Op.JUMP_VIA_FINALLY -> {
                    val target = code[pc++]; val hd = code[pc++]; val sd = code[pc++]; val st = code[pc++]
                    f.pc = pc
                    tick()
                    pc = jumpViaFinally(f, target, hd, sd, st)
                }
                Op.CREATE_ARGUMENTS -> f.push(realm.createArguments(f.args, f.argc, f.fn, f.code.strict || !f.code.hasSimpleParams))
                Op.LOAD_REST -> { val i = code[pc++]; val arr = JSArray(realm.arrayProto); for (k in i until f.argc) arr.dense.add(f.args[k]); f.push(arr) }
                Op.LOAD_NEW_TARGET_RAW -> f.push(f.newTarget ?: Undefined)
                Op.LOAD_FUNC -> f.push(f.fn ?: Undefined)
                Op.LOAD_HOME_RAW -> f.push(f.homeOverride ?: f.fn?.homeObject ?: Undefined)
                Op.TO_STRING -> { val v = f.stack[f.sp - 1]; if (v !is String) { f.pc = pc; if (v is JSSymbol) throw realm.typeError("Cannot convert a Symbol value to a string"); f.stack[f.sp - 1] = JS.toString(v) } }
                Op.REQUIRE_OBJECT_COERCIBLE -> { val key = code[pc++]; val v = f.stack[f.sp - 1]; if (JS.isNullish(v)) { f.pc = pc; throw cannotDestructure(f, v, if (key >= 0) consts[key] as String else null) } }
                Op.TO_OBJECT -> { f.pc = pc; f.stack[f.sp - 1] = JS.toObject(f.stack[f.sp - 1]) }
                Op.COPY_DATA_PROPS -> {
                    val n = code[pc++]
                    val keys = HashSet<Any>(); for (i in 0 until n) keys.add(JS.toPropertyKey(f.stack[--f.sp]))
                    val src = f.stack[--f.sp]
                    f.pc = pc
                    val o = JSObject(realm.objectProto); copyDataProps(o, src, keys); f.push(o)
                }
                Op.IMPORT_DYNAMIC -> { val spec = f.stack[--f.sp]; f.pc = pc; f.push(realm.dynamicImport(spec, f.code.fileName)) }
                Op.IMPORT_META -> f.push(realm.importMeta(f.code.fileName))
                Op.LOAD_IMPORT -> { var s = f.scope!!; var h = code[pc++]; while (h-- > 0) s = s.parent!!; val b = s.slots[code[pc++]]; val k = code[pc++]; f.pc = pc; f.push(if (b is ImportRef) importValue(b, consts[k]) else b) }
                Op.DEBUGGER -> {}
            else -> throw IllegalStateException("Unknown opcode $op at ${pc - 1} in ${f.code.name}")
        }
        return pc
    }

    /** "el.replaceChildren is not a function": names the callee from the source when the call op at [f]'s pc has one. */
    /** "Cannot destructure property 'a' of 'init' as it is undefined." (V8 names the first property and the source text of what was destructured). */
    private fun cannotDestructure(f: Frame, v: Any?, key: String?): JSException {
        val what = if (v === JSNull) "null" else "undefined"
        val src = f.code.calleeText(f.pc) ?: what
        return realm.typeError(if (key != null) "Cannot destructure property '$key' of '$src' as it is $what." else "Cannot destructure '$src' as it is $what.")
    }
    /** `o` isn't iterable at the iteration whose source is at the frame's pc: "o.f is not iterable". */
    private fun notIterable(f: Frame, v: Any?): JSException = realm.typeError(f.code.calleeText(f.pc)?.let { "$it is not iterable" } ?: iterableText(v))

    private fun notCallable(f: Frame, v: Any?, what: String): JSException {
        val name = f.code.calleeText(f.pc, stripNew = what == "a constructor")   // a `new` callee's node starts at the keyword
        return realm.typeError(if (name != null) "$name is not $what" else "${describeCallee(v)} is not $what")
    }

    /** The JS stack now, innermost first (at most [max] lines). Walks frames: for error reports only, never in the hot loop. */
    fun jsStack(max: Int = 10): List<StackLine> {
        val out = ArrayList<StackLine>()
        var f = currentFrame; var steps = 0
        while (f != null && out.size < max && steps++ < 1000) {
            val c = f.code; val pc = maxOf(f.pc - 1, 0)
            val name = f.fn?.let { fn -> (fn.getOwnData("name") as? String)?.ifEmpty { null } ?: c.name.ifEmpty { "<anonymous>" } } ?: ""
            out.add(StackLine(name, c.fileName, c.lineAt(pc), c.colAt(pc)))
            f = f.caller ?: f.outer
        }
        return out
    }

    /** The name V8 gives code made by `eval`/`Function` called from the running frame: "eval at caller (script:line:col)", nested for eval inside eval. */
    fun evalOrigin(f: Frame? = currentFrame): String {
        if (f == null) return "eval at <anonymous> (<anonymous>)"
        val c = f.code; val pc = maxOf(f.pc - 1, 0)
        val name = f.fn?.let { fn -> (fn.getOwnData("name") as? String)?.ifEmpty { null } ?: c.name.ifEmpty { null } } ?: "<anonymous>"
        val where = if (c.fileName.startsWith("eval at ")) c.fileName else "${c.fileName}:${c.lineAt(pc)}:${c.colAt(pc)}"
        return "eval at $name ($where)"
    }

    fun describeCallee(v: Any?): String = when (v) { is String -> "\"$v\""; is JSObject -> if (v.isCallable) "function" else "object"; else -> JS.toStringSafe(v) }

    fun callValue(fn: Any?, thisV: Any?, args: Array<Any?>): Any? {
        if (fn is JSFunctionBase) return fn.call(thisV, args)
        if (fn is JSObject && fn.isCallable) return realm.call(fn, thisV, args)
        throw realm.typeError("${describeCallee(fn)} is not a function")
    }

    fun arrayFromList(v: Any?): Array<Any?> = if (v is JSArray && v.sparseLength < 0) Array(v.dense.size) { val x = v.dense[it]; if (x === Hole) Undefined else x } else throw realm.typeError("Spread argument is not an array")

    private fun setFnName(fn: JSFunctionBase, key: Any, prefix: String? = null) {
        val base = when (key) { is JSSymbol -> key.description?.let { "[$it]" } ?: ""; is PrivateKey -> "#" + key.name; else -> JS.toString(key) }
        val nm = if (prefix != null) "$prefix $base" else base
        val cur = fn.ownSlot("name")
        if (cur === Absent || (cur !is Accessor && (cur == "" || cur == null))) fn.defineData("name", nm, PC)
    }

    // ---- inline-cached property access (entries and their validity rules: see PropIC)
    private val MISS = Any()

    /** Reads [key] through entry [e], whose receiver shape already matched [start]'s: the value, or MISS when the chain, the property or its kind changed. */
    private fun icGetHit(start: JSObject, e: PropIC, recv: Any?): Any? {
        var h = start
        val d = e.depth
        if (d > 0) {
            h = h.proto ?: return MISS; if (h.shape.cacheIdentity !== e.h1) return MISS
            if (d > 1) { h = h.proto ?: return MISS; if (h.shape.cacheIdentity !== e.h2) return MISS
                if (d > 2) { h = h.proto ?: return MISS; if (h.shape.cacheIdentity !== e.h3) return MISS } }
        }
        val i = e.idx
        if (i < 0) return if (h.proto == null) Undefined else MISS
        val v = h.slots[i]
        if (!e.accessor) return v
        val g = (v as Accessor).get   // an accessor: call it with the original receiver, as JSObject.get does
        return if (g is JSObject && g.isCallable) realm.call(g, recv, NO_ARGS) else Undefined
    }

    fun getPropIC(o: Any?, key: Any, code: FunctionCode, ici: Int): Any? {
        val start: JSObject = when (o) { is JSObject -> o; is String -> realm.stringProto; is Double -> realm.numberProto; else -> return getProp(o, key) }
        val id = start.shape.cacheIdentity
        var e = code.ics[ici]
        while (e != null) { if (e.shape === id) { val v = icGetHit(start, e, o); if (v !== MISS) { if (OP_PROFILE) OpProfile.props[0]++; return v } }; e = e.next }
        if (OP_PROFILE) { OpProfile.props[3]++; if (start.shape === Shape.DICT) { OpProfile.props[1]++; OpProfile.natives.merge("DICT " + start.javaClass.simpleName + " n=" + (if (start.propCount > 64) ">64" else if (start.propCount > 20) ">20" else "<=20") + " key=" + key, 1L, Long::plus) } else if (o !is JSObject) OpProfile.props[2]++ else if (code.ics[ici] != null) OpProfile.props[7]++ }
        val v = if (o is JSObject) o.get(key, o) else getProp(o, key)
        if (Shape.ENABLED) icFillGet(start, key, code, ici)
        return v
    }

    /** Remembers where [key] is (or that it is nowhere) for objects of [start]'s shape, if that can be validated with shapes alone. */
    private fun icFillGet(start: JSObject, key: Any, code: FunctionCode, ici: Int) {
        if (key !is String || key == "length" || Shape.isIndexName(key)) return
        var h = start; var depth = 0
        var h1: Shape? = null; var h2: Shape? = null; var h3: Shape? = null
        while (true) {
            val sh = h.shape
            if (sh === Shape.DICT) return
            val idx = sh.indexOf(key)
            if (idx >= 0) {
                code.ics[ici] = PropIC.chain(code.ics[ici], start.shape, idx, depth, h1, h2, h3, null, sh.flags[idx].toInt() and 8 != 0); return
            }
            val nx = h.proto
            if (nx == null) { code.ics[ici] = PropIC.chain(code.ics[ici], start.shape, -1, depth, h1, h2, h3, null); return }
            if (++depth > 3) return
            h = nx
            when (depth) { 1 -> h1 = h.shape; 2 -> h2 = h.shape; else -> h3 = h.shape }
        }
    }

    fun setPropIC(o: Any?, key: Any, v: Any?, strict: Boolean, code: FunctionCode, ici: Int) {
        if (o is JSObject) {
            val s = o.shape
            val id = s.cacheIdentity
            var e = code.ics[ici]
            while (e != null) {
                if (e.shape === id) {
                    if (e.idx >= 0) { if (OP_PROFILE) OpProfile.props[4]++; o.slots[e.idx] = v; return }
                    val ns = e.newShape?.get()
                    if (ns != null && o.extensible && icChainAbsent(o, e)) {
                        val n = s.count
                        if (n == o.slots.size) o.slots = o.slots.copyOf(if (n < 4) 4 else n * 2)
                        if (OP_PROFILE) OpProfile.props[5]++; o.slots[n] = v; o.shape = ns; return
                    }
                }
                e = e.next
            }
            if (OP_PROFILE) OpProfile.props[6]++
            setProp(o, key, v, strict)
            if (Shape.ENABLED) icFillSet(o, s, key, code, ici)
            return
        }
        setProp(o, key, v, strict)
    }

    /** The chain above [o] still has the shapes in [e] (the name is absent) and ends where it did. */
    private fun icChainAbsent(o: JSObject, e: PropIC): Boolean {
        var h: JSObject = o
        val d = e.depth
        if (d > 0) {
            h = h.proto ?: return false; if (h.shape.cacheIdentity !== e.h1) return false
            if (d > 1) { h = h.proto ?: return false; if (h.shape.cacheIdentity !== e.h2) return false
                if (d > 2) { h = h.proto ?: return false; if (h.shape.cacheIdentity !== e.h3) return false } }
        }
        return h.proto == null
    }

    /** After a slow set on [o] (whose shape was [before]): cache the overwrite of an own data property, or the addition of a new name. */
    private fun icFillSet(o: JSObject, before: Shape, key: Any, code: FunctionCode, ici: Int) {
        if (key !is String || key == "length" || Shape.isIndexName(key) || before === Shape.DICT) return
        val sh = o.shape
        if (sh === before) {   // an overwrite: the name was an own writable data property
            val idx = sh.indexOf(key)
            if (idx >= 0 && sh.flags[idx].toInt() and (PW or 8) == PW) code.ics[ici] = PropIC.chain(code.ics[ici], sh, idx, 0, null, null, null, null)
            return
        }
        // an addition: one new slot, and nothing on the chain has the name (so no setter, no read-only property)
        if (sh === Shape.DICT || sh.count != before.count + 1 || sh.keys[before.count] != key || sh.flags[before.count].toInt() != PWEC) return
        var h: JSObject = o; var depth = 0
        var h1: Shape? = null; var h2: Shape? = null; var h3: Shape? = null
        while (true) {
            val nx = h.proto ?: break
            if (++depth > 3) return
            h = nx
            val hs = h.shape
            if (hs === Shape.DICT || hs.indexOf(key) >= 0) return
            when (depth) { 1 -> h1 = hs; 2 -> h2 = hs; else -> h3 = hs }
        }
        code.ics[ici] = PropIC.chain(code.ics[ici], before, -1, depth, h1, h2, h3, sh)
    }

    /** DEFINE_PROP of an object literal: the same literal makes objects of one shape, so adding the name is a cached transition. */
    private fun defineIC(o: JSObject, key: Any, v: Any?, code: FunctionCode, ici: Int) {
        val s = o.shape
        val id = s.cacheIdentity
        var e = code.ics[ici]
        while (e != null) {
            val ns = if (e.shape === id) e.newShape?.get() else null
            if (ns != null) {
                val n = s.count
                if (n == o.slots.size) o.slots = o.slots.copyOf(if (n < 4) 4 else n * 2)
                o.slots[n] = v; o.shape = ns; return
            }
            e = e.next
        }
        o.defineOwnProperty(key, Desc(v, writable = true, enumerable = true, configurable = true))
        val sh = o.shape
        if (Shape.ENABLED && key is String && !Shape.isIndexName(key) && s !== Shape.DICT && sh !== Shape.DICT && sh.count == s.count + 1 && sh.keys[s.count] == key && o.extensible && sh.flags[s.count].toInt() == PWEC)
            code.ics[ici] = PropIC.chain(code.ics[ici], s, -1, 0, null, null, null, sh)
    }

    // ---- property access
    fun getProp(o: Any?, key: Any): Any? = when (o) {
        is JSObject -> if (JsDebug.anyRead == null) o.get(key, o) else o.get(key, o).also { v -> if (key is String) JsDebug.anyRead?.invoke(o, key, v) }
        is String -> if (key == "length") o.length.toDouble() else { val i = JS.arrayIndex(key); if (i >= 0 && i < o.length) o[i].toString() else realm.stringProto.get(key, o) }
        is Double, is Int -> realm.numberProto.get(key, o)
        is Boolean -> realm.booleanProto.get(key, o)
        is JSSymbol -> realm.symbolProto.get(key, o)
        is BigInteger -> realm.bigintProto.get(key, o)
        Undefined, JSNull, null -> throw cannotRead(o, key)
        else -> Undefined
    }
    private fun cannotRead(o: Any?, key: Any?): JSException =
        if (key === realm.symIterator) realm.typeError("${JS.toStringSafe(o)} is not iterable (cannot read property Symbol(Symbol.iterator))")
        else realm.typeError("Cannot read properties of ${JS.toStringSafe(o)} (reading '${JS.toStringSafe(key)}')")

    fun getElem(o: Any?, k: Any?): Any? {
        if (k is Double) {
            val i = k.toInt()
            if (i.toDouble() == k && i >= 0) {
                if (o is JSArray && o.sparseLength < 0) { if (i < o.dense.size) { val v = o.dense[i]; if (v !== Hole) return v } }
                else if (o is String) return if (i < o.length) o[i].toString() else Undefined
                else if (o is TypedArrayLike) return o.getIndexed(i)
            }
        }
        if (JS.isNullish(o)) throw cannotRead(o, k)
        return getProp(o, JS.toPropertyKey(k))
    }

    fun setProp(o: Any?, key: Any, v: Any?, strict: Boolean) {
        when (o) {
            is JSObject -> { if (!o.set(key, v, o) && strict) throw realm.setFailure(o, key) }
            Undefined, JSNull, null -> throw realm.typeError("Cannot set properties of ${JS.toStringSafe(o)} (setting '${JS.toStringSafe(key)}')")
            else -> { val proto = JS.toObject(o); val ok = proto.set(key, v, o); if (!ok && strict) throw (if (o is String && JS.arrayIndex(key) >= 0 && JS.arrayIndex(key) < o.length) realm.typeError("Cannot assign to read only property '${JS.toStringSafe(key)}' of string '$o'") else realm.typeError("Cannot create property '${JS.toStringSafe(key)}' on ${JS.typeOf(o)} '${JS.toStringSafe(o)}'")) }
        }
    }

    fun setElem(o: Any?, k: Any?, v: Any?, strict: Boolean) {
        if (k is Double && o is JSArray && o.sparseLength < 0 && o.extensible) {
            val i = k.toInt()
            if (i.toDouble() == k && i >= 0) {
                if (i < o.dense.size && o.dense[i] !== Hole) { o.dense[i] = v; return }
                if (i == o.dense.size && o.lengthWritable && o.proto === realm.arrayProto && !realm.arrayProtoHasIndices) { o.dense.add(v); return }
            }
        }
        if (k is Double && o is TypedArrayLike) { val i = k.toInt(); if (i.toDouble() == k) { o.setIndexed(i, v); return } }
        if (JS.isNullish(o)) throw realm.typeError("Cannot set properties of ${JS.toStringSafe(o)} (setting '${JS.toStringSafe(k)}')")
        setProp(o, JS.toPropertyKey(k), v, strict)
    }

    fun deleteProp(o: Any?, key: Any, strict: Boolean): Boolean {
        if (JS.isNullish(o)) throw realm.typeError("Cannot convert undefined or null to object")
        val obj = JS.toObject(o)
        val ok = obj.delete(key)
        if (!ok && strict) throw realm.typeError("Cannot delete property '${JS.toStringSafe(key)}' of ${realm.objectLabel(o)}")
        return ok
    }

    // ---- private names
    fun getPrivate(o: Any?, key: PrivateKey): Any? {
        val p = (o as? JSObject)?.privates?.get(key) ?: throw realm.typeError("Cannot read private member #${key.name} from an object whose class did not declare it")
        if (p.isAccessor) { val g = p.getter; if (!JS.isCallable(g)) throw realm.typeError("'#${key.name}' was defined without a getter"); return callValue(g, o, NO_ARGS) }
        return p.value
    }
    fun setPrivate(o: Any?, key: PrivateKey, v: Any?) {
        val p = (o as? JSObject)?.privates?.get(key) ?: throw realm.typeError("Cannot write private member #${key.name} to an object whose class did not declare it")
        if (p.isAccessor) { val s = p.setter; if (!JS.isCallable(s)) throw realm.typeError("'#${key.name}' was defined without a setter"); callValue(s, o, arrayOf(v)); return }
        if (p.flags and 16 != 0) throw realm.typeError("Private method is not writable")
        p.value = v
    }
    private fun installPrivate(o: JSObject, m: PrivMethod) {
        val map = o.privates ?: HashMap<PrivateKey, Prop>().also { o.privates = it }
        val ex = map[m.key]
        when (m.kind) {
            0 -> { if (ex != null) throw realm.typeError("Cannot initialize private methods twice on the same object"); map[m.key] = Prop(m.fn, 16) }
            1 -> if (ex != null && ex.isAccessor) ex.getter = m.fn else map[m.key] = Prop.accessor(m.fn, Undefined, 0)
            2 -> if (ex != null && ex.isAccessor) ex.setter = m.fn else map[m.key] = Prop.accessor(Undefined, m.fn, 0)
        }
    }

    fun initFields(fn: Closure?, thisV: Any?) {
        if (fn == null) return
        val o = thisV as? JSObject ?: return
        fn.privateMethods?.let { pm ->
            if (o.privates?.keys?.any { k -> pm.any { it.key === k } } == true) throw realm.typeError("Cannot initialize private methods twice on the same object")
            for (m in pm) installPrivate(o, m)
        }
        val fields = fn.fields ?: return
        for (fd in fields) {
            val v = if (fd.init is JSObject && (fd.init as JSObject).isCallable) callValue(fd.init, o, NO_ARGS) else Undefined
            if (fd.isPrivate) {
                val map = o.privates ?: HashMap<PrivateKey, Prop>().also { o.privates = it }
                if (map.containsKey(fd.key)) throw realm.typeError("Cannot initialize #${(fd.key as PrivateKey).name} twice on the same object")
                map[fd.key as PrivateKey] = Prop(v, PW)
            } else {
                if (v is Closure && (v.getOwnData("name") as? String).isNullOrEmpty()) setFnName(v, fd.key)
                o.defineOwnProperty(fd.key, Desc(v, writable = true, enumerable = true, configurable = true), true)
            }
        }
    }

    private fun classInit(ctor: Closure, heritage: Any?, name: String): JSObject {
        val protoParent: JSObject?; val ctorParent: JSObject
        if (heritage === TDZ) { protoParent = realm.objectProto; ctorParent = realm.functionProto }
        else if (heritage === JSNull) { protoParent = null; ctorParent = realm.functionProto }
        else {
            if (!JS.isConstructor(heritage)) throw realm.typeError("Class extends value ${JS.toStringSafe(heritage)} is not a constructor or null")
            val pp = (heritage as JSObject).get("prototype", heritage)
            if (pp !is JSObject && pp !== JSNull) throw realm.typeError("Class extends value does not have valid prototype property")
            protoParent = pp as? JSObject; ctorParent = heritage
        }
        val proto = JSObject(protoParent)
        ctor.setProto(ctorParent)
        ctor.defineData("prototype", proto, 0)
        proto.defineData("constructor", ctor, PWC)
        ctor.homeObject = proto
        if (name.isNotEmpty()) ctor.defineData("name", name, PC)
        return proto
    }

    fun copyDataProps(target: JSObject, src: Any?, excluded: Set<Any>) {
        if (JS.isNullish(src)) return
        val from = JS.toObject(src)
        if (from is JSArray && from.sparseLength < 0 && from.propCount == 0 && excluded.isEmpty()) {
            for ((i, v) in from.dense.withIndex()) if (v !== Hole) target.defineOwnProperty(i.toString(), Desc(v, writable = true, enumerable = true, configurable = true))
            return
        }
        for (k in from.ownKeys()) {
            if (k in excluded) continue
            if (!from.isEnumerableOwn(k)) continue
            target.defineOwnProperty(k, Desc(from.get(k, from), writable = true, enumerable = true, configurable = true))
        }
    }

    // ---- names (dynamic scopes)
    private fun loadName(scope: Scope?, name: String, typeofMode: Boolean, thisOut: Array<Any?>?): Any? {
        var s = scope
        while (s != null) {
            if (s is WithScope) {
                if (s.obj.hasProperty(name) && !unscopable(s.obj, name)) { thisOut?.set(0, s.obj); return s.obj.get(name, s.obj) }
            } else {
                val info = s.info
                val v = info?.vars?.get(name)
                if (v != null && v.captured && v.slot >= 0 && v.slot < s.slots.size) {
                    val x = s.slots[v.slot]
                    if (x === TDZ) throw tdzError(name)
                    return if (x is ImportRef) importValue(x, name) else x
                }
                s.extra?.let { if (it.containsKey(name)) return it[name] }
            }
            s = s.parent
        }
        if (name == "this") return realm.global   // pseudo-variables of an arrow made by a global eval: nothing around it binds them
        if (name == "new.target") return Undefined
        return realm.getGlobal(name, typeofMode)
    }
    private class Box(val v: Any?)
    /** The value of the pseudo-variable [name] ("this", "new.target", "%home") that the nearest enclosing function scope holds, or null. */
    private fun pseudoOf(scope: Scope?, name: String): Box? {
        var s = scope
        while (s != null) {
            val v = s.info?.vars?.get(name)
            if (v != null && v.captured && v.slot >= 0 && v.slot < s.slots.size) return Box(s.slots[v.slot])
            s = s.parent
        }
        return null
    }
    private fun unscopable(o: JSObject, name: String): Boolean {
        val u = o.get(realm.symUnscopables, o)
        return u is JSObject && JS.toBoolean(u.get(name, u))
    }
    private fun storeName(scope: Scope?, name: String, value: Any?, strict: Boolean, init: Boolean) {
        var s = scope
        while (s != null) {
            if (s is WithScope) {
                if (s.obj.hasProperty(name) && !unscopable(s.obj, name)) { if (!s.obj.set(name, value, s.obj) && strict) throw realm.typeError("Cannot assign to read only property '$name'"); return }
            } else {
                val v = s.info?.vars?.get(name)
                if (v != null && v.captured && v.slot >= 0 && v.slot < s.slots.size) {
                    if (!init && s.slots[v.slot] === TDZ) throw tdzError(name)
                    if (!init && v.isConst) throw realm.typeError("Assignment to constant variable.")
                    if (!init && v.kind == "fnname") { if (strict) throw realm.typeError("Assignment to constant variable."); return }
                    s.slots[v.slot] = value; return
                }
                s.extra?.let { if (it.containsKey(name)) { it[name] = value; return } }
            }
            s = s.parent
        }
        realm.setGlobal(name, value, strict)
    }
    private fun deleteName(scope: Scope?, name: String): Boolean {
        var s = scope
        while (s != null) {
            if (s is WithScope) { if (s.obj.hasProperty(name)) return s.obj.delete(name) }
            else {
                val v = s.info?.vars?.get(name)
                if (v != null && v.captured) return false
                s.extra?.let { if (it.containsKey(name)) { it.remove(name); return true } }
            }
            s = s.parent
        }
        if (!realm.global.hasOwn(name)) return true
        return realm.global.delete(name)
    }
    private fun declareNameVar(scope: Scope?, name: String) {
        var s = scope
        while (s != null) {
            val info = s.info
            // a `var` made by eval may not redeclare a let/const/class between the eval and the variable environment it declares into
            if (s !is WithScope && info != null && info.kind != "catch") { val l = info.vars[name]; if (l != null && l.lexical) throw realm.syntaxError("Identifier '$name' has already been declared") }
            if (s !is WithScope && info != null && (info.kind == "function" || info.kind == "module")) {
                if (info.vars[name]?.captured == true) return
                val m = s.extra ?: HashMap<String, Any?>().also { s.extra = it }
                if (!m.containsKey(name)) m[name] = Undefined
                return
            }
            s = s.parent
        }
        realm.declareGlobalVar(name, configurable = true)
    }

    /** Indirect eval (`(0, eval)(src)`, `eval?.(src)`, `window.eval(src)`): global scope, its own lexical environment; strict code keeps its `var`s too. */
    fun indirectEval(src: String): Any? {
        JsDebug.evalSource?.invoke(src)
        val prog = try { Parser(src).parseProgram() } catch (e: SyntaxErrorEx) { throw realm.syntaxError(e.text) }
        val an = Analyzer(prog, GLOBAL_EVAL_PARENT, prog.strict)
        an.run()
        val code = try { Compiler(an, evalOrigin()).compileProgram(prog) } catch (e: IllegalStateException) { throw realm.syntaxError(e.message ?: "Syntax error") }
        return runProgram(code, realm.global)
    }
    private val GLOBAL_EVAL_PARENT = ScopeInfo("global", null, null).also { it.dynamic = true }

    /** What the code of a direct eval may use (`super`, `new.target`, private names) given the scopes around the call. */
    private fun evalContext(info: ScopeInfo): EvalCtx {
        var fnScope: ScopeInfo? = null
        val names = HashSet<String>()
        var x: ScopeInfo? = info
        while (x != null) {
            if (x.kind == "class") for (k in x.vars.keys) if (k.startsWith("#")) names.add(k)
            if (fnScope == null && x.kind == "function" && !x.fnIsArrow) fnScope = x
            x = x.parent
        }
        val k = fnScope?.fnKind
        return EvalCtx(superProp = k != null && k != "normal", superCall = k == "derivedConstructor", newTarget = fnScope != null, inField = k == "classField", privateNames = names)
    }

    private fun directEval(src: String, f: Frame, info: ScopeInfo, strict: Boolean): Any? {
        JsDebug.evalSource?.invoke(src)
        val prog = try { Parser(src, strictCode = strict, ctx = evalContext(info)).parseProgram() } catch (e: SyntaxErrorEx) { throw realm.syntaxError(e.text) }
        val evalStrict = strict || prog.strict
        val an = Analyzer(prog, info, evalStrict)
        an.run()
        val code = try { Compiler(an, evalOrigin(f)).compileProgram(prog) } catch (e: IllegalStateException) { throw realm.syntaxError(e.message ?: "Syntax error") }
        val nf = Frame(f.fn, code)
        nf.thisVal = f.thisVal; nf.newTarget = f.newTarget
        nf.homeOverride = f.homeOverride ?: f.fn?.homeObject
        if (f.code.isArrow) {
            // an arrow has no `this`, `new.target` or home object of its own: they are those of the function around it
            pseudoOf(f.scope, "this")?.let { nf.thisVal = it.v }
            pseudoOf(f.scope, "new.target")?.let { nf.newTarget = it.v }
            pseudoOf(f.scope, "%home")?.let { nf.homeOverride = it.v as? JSObject }
        }
        nf.scope = f.scope
        nf.args = f.args; nf.argc = f.argc
        return execute(nf)
    }

    // ---- iteration
    /** What a builtin's "is not iterable" says when there is no source text to show: "number 1", "object", "undefined" (plus V8's explanation). */
    private fun iterableText(o: Any?): String = when (o) {
        null, Undefined -> "undefined"
        JSNull -> "object null"
        is JSObject -> "object"
        else -> JS.typeOf(o) + " " + JS.toStringSafe(o).take(40)
    } + " is not iterable (cannot read property Symbol(Symbol.iterator))"
    fun getIterator(o: Any?, at: Frame? = null): IterRecord {
        if (o is JSArray && realm.arrayIterIntact() && o.proto === realm.arrayProto && !o.hasOwn(realm.symIterator)) {
            val r = IterRecord(o, null); r.array = o; return r
        }
        val m = (if (JS.isNullish(o)) null else getMethod(o, realm.symIterator)) ?: throw (if (at != null) notIterable(at, o) else realm.typeError(iterableText(o)))
        val it = callValue(m, o, NO_ARGS)
        if (it !is JSObject) throw realm.typeError("Result of the Symbol.iterator method is not an object")
        return IterRecord(it, it.get("next", it))
    }
    /** Like [getIterator] but never uses the array fast path (the record always has a real iterator object). */
    fun getIteratorObject(o: Any?): IterRecord {
        val m = (if (JS.isNullish(o)) null else getMethod(o, realm.symIterator)) ?: throw realm.typeError(iterableText(o))
        val it = callValue(m, o, NO_ARGS)
        if (it !is JSObject) throw realm.typeError("Result of the Symbol.iterator method is not an object")
        return IterRecord(it, it.get("next", it))
    }
    fun getAsyncIterator(o: Any?): IterRecord {
        val m = getMethod(o, realm.symAsyncIterator)
        if (m == null) {
            val sync = getIterator(o)
            val wrapped = realm.createAsyncFromSyncIterator(sync)
            return IterRecord(wrapped, (wrapped as JSObject).get("next", wrapped)).also { it.async = true }
        }
        val it = callValue(m, o, NO_ARGS)
        if (it !is JSObject) throw realm.typeError("Result of the Symbol.asyncIterator method is not an object")
        return IterRecord(it, it.get("next", it)).also { r -> r.async = true }
    }
    fun getMethod(o: Any?, key: Any): Any? {
        val f = if (o is JSObject) o.get(key, o) else getProp(o, key)
        if (JS.isNullish(f)) return null
        if (!JS.isCallable(f)) throw realm.typeError("${JS.toStringSafe(key)} is not a function")
        return f
    }

    /** Next value or Hole when done. */
    fun iterStep(rec: IterRecord): Any? {
        if (rec.done) return Hole
        val arr = rec.array
        if (arr != null) {
            if (rec.index < arr.length) { val v = arr.getIndex(rec.index++); return if (v === Hole) Undefined else v }
            rec.done = true; return Hole
        }
        val r = callValue(rec.next, rec.iterator, NO_ARGS)
        if (r !is JSObject) { rec.done = true; throw realm.typeError("Iterator result ${JS.toStringSafe(r)} is not an object") }
        if (JS.toBoolean(r.get("done", r))) { rec.done = true; return Hole }
        return r.get("value", r)
    }
    fun closeIter(rec: IterRecord) {
        if (rec.done) return
        rec.done = true
        if (rec.array != null) return
        val it = rec.iterator as? JSObject ?: return
        val ret = it.get("return", it)
        if (JS.isNullish(ret)) return
        var r = callValue(ret, it, NO_ARGS)
        if (rec.async && r is JSObject) r = realm.awaitSync(r)   // for-await closes by awaiting return(); best effort without suspending
        if (r !is JSObject) throw realm.typeError("Iterator result is not an object")
    }

    /** Iterate any iterable; [f] returns false to stop (closing the iterator). */
    fun iterate(o: Any?, at: Frame? = null, f: (Any?) -> Boolean) {
        val rec = getIterator(o, at)
        while (true) {
            val v = iterStep(rec)
            if (v === Hole) return
            val cont = try { f(v) } catch (e: Throwable) { try { closeIter(rec) } catch (x: Throwable) {}; throw e }
            if (!cont) { closeIter(rec); return }
        }
    }

    private fun forInIter(o: Any?): ForInIter {
        if (JS.isNullish(o)) return ForInIter(null, emptyList())
        val obj = JS.toObject(o)
        val keys = ArrayList<String>(); val seen = HashSet<String>()
        var x: JSObject? = obj
        var guard = 0
        while (x != null && guard++ < 1000) {
            for (k in x.ownKeys()) {
                if (k !is String) continue
                if (!seen.add(k)) continue
                if (x.isEnumerableOwn(k)) keys.add(k)
            }
            x = x.getProto()
        }
        return ForInIter(obj, keys)
    }

    // ---- finally machinery
    /** For RETURN with pending finally handlers: returns finally pc or -1 to really return. */
    /** RETURN_VIA_FINALLY and END_FINALLY (outside [loop]): [Frame.pc] is already set. Returns [CONTINUE] with the next pc in `f.pc`, or the value the frame returns. */
    private fun finallyOp(op: Int, f: Frame): Any? {
        val v: Any?
        if (op == Op.RETURN_VIA_FINALLY) v = f.stack[--f.sp]
        else {
            val p = f.pending!!.removeAt(f.pending!!.size - 1)
            when (p.type) {
                Completion.NORMAL -> return CONTINUE
                Completion.THROW -> throw JSException(p.value)
                Completion.TERMINATE -> throw p.value as ScriptTerminated
                Completion.JUMP -> { tick(); f.pc = jumpViaFinally(f, p.target, p.hDepth, p.sDepth, p.stDepth); return CONTINUE }
                else -> v = p.value
            }
        }
        val target = finallyForReturn(f, v)
        if (target >= 0) { f.pc = target; return CONTINUE }
        return if (f.isConstruct) constructResult(f, v) else v
    }

    private fun finallyForReturn(f: Frame, v: Any?): Int {
        val hs = f.handlers
        while (hs != null && hs.isNotEmpty()) {
            val h = hs.removeAt(hs.size - 1)
            f.scope = h.scope; f.scopeDepth = h.scopeDepth
            if (h.type == 1) { val rec = f.stack[h.sp - 1]; f.sp = h.sp - 1; if (rec is IterRecord) closeIter(rec); continue }
            f.sp = h.sp
            if (h.finallyPc >= 0) { pendingPush(f, Completion(Completion.RETURN, v)); return h.finallyPc }
        }
        return -1
    }

    private fun jumpViaFinally(f: Frame, target: Int, hd: Int, sd: Int, st: Int): Int {
        val hs = f.handlers
        while (hs != null && hs.size > hd) {
            val h = hs.removeAt(hs.size - 1)
            f.scope = h.scope; f.scopeDepth = h.scopeDepth
            if (h.type == 1) { val rec = f.stack[h.sp - 1]; f.sp = h.sp - 1; if (rec is IterRecord) closeIter(rec); continue }
            f.sp = h.sp
            if (h.finallyPc >= 0) { pendingPush(f, Completion(Completion.JUMP, null, target, hd, sd, st)); return h.finallyPc }
        }
        while (f.scopeDepth > sd) { f.scope = f.scope!!.parent; f.scopeDepth-- }
        f.sp = st
        return target
    }

    // ================================================================== generators
    private fun startGenerator(fn: Closure, f: Frame): Any? {
        val r = run(f)   // runs prologue until GEN_START
        if (r !is Suspended) return r
        val protoV = fn.get("prototype", fn)
        val proto = if (protoV is JSObject) protoV else if (fn.code.isAsync) realm.asyncGeneratorProto else realm.generatorProto
        if (fn.code.isAsync) return realm.newAsyncGenerator(proto, f)
        val g = JSGenerator(proto, f)
        f.generator = g
        return g
    }

    /** Resume a generator: mode 0 next, 1 throw, 2 return. Returns iterator result object. */
    fun resumeGenerator(g: JSGenerator, mode: Int, value: Any?): JSObject {
        when (g.state) {
            2 -> throw realm.typeError("Generator is already running")
            3 -> return when (mode) { 1 -> throw JSException(value); 2 -> realm.iterResult(value, true); else -> realm.iterResult(Undefined, true) }
            0 -> if (mode != 0) { g.state = 3; if (mode == 1) throw JSException(value); return realm.iterResult(value, true) }
        }
        g.state = 2
        val f = g.frame
        try {
            val r = resumeFrame(f, mode, value)
            if (r is Suspended) { g.state = 1; return if (r.value is RawIterResult) (r.value as RawIterResult).obj else realm.iterResult(r.value, false) }
            g.state = 3
            return realm.iterResult(r, true)
        } catch (e: Throwable) { g.state = 3; throw e }
    }

    class RawIterResult(val obj: JSObject)

    /** Continue a suspended frame with a value/throw/return. */
    fun resumeFrame(f: Frame, mode: Int, value: Any?): Any? {
        if (f.delegate != null) {
            val aw = f.delegAwait
            val r: Any?
            if (aw >= 0) {
                f.delegAwait = -1
                if (mode == 1) { f.delegate = null; val nf = unwind(f, f, value) ?: throw JSException(value); return run(nf) }
                r = handleDelegateResult(f, value, aw)
            } else r = delegateStep(f, value, mode)
            if (r is Suspended) return r
            if (r is DelegateReturn) { return completeReturn(f, r.value) }
            f.push(r)
            return run(f)
        }
        when (mode) {
            0 -> { f.push(value); return run(f) }
            1 -> {
                val nf = unwind(f, f, value) ?: throw JSException(value)
                return run(nf)
            }
            else -> return completeReturn(f, value)
        }
    }

    private class DelegateReturn(val value: Any?)

    private fun completeReturn(f: Frame, value: Any?): Any? {
        val target = finallyForReturn(f, value)
        if (target < 0) return value
        f.pc = target
        return run(f)
    }

    private fun isAsyncGeneratorFrame(f: Frame) = f.code.isAsync && f.code.isGenerator

    /** yield* step. Returns Suspended (to yield), DelegateReturn (outer return), or the final value. */
    private fun delegateStep(f: Frame, received: Any?, mode: Int): Any? {
        val rec = f.delegate!!
        val it = rec.iterator as JSObject
        val asyncGen = isAsyncGeneratorFrame(f)
        val res: Any?
        when (mode) {
            0 -> res = callValue(rec.next, it, arrayOf(received))
            1 -> {
                val th = it.get("throw", it)
                if (JS.isNullish(th)) { f.delegate = null; closeIter(rec); throw realm.typeError("The iterator does not provide a 'throw' method") }
                res = callValue(th, it, arrayOf(received))
            }
            else -> {
                val rt = it.get("return", it)
                if (JS.isNullish(rt)) { f.delegate = null; return DelegateReturn(received) }
                res = callValue(rt, it, arrayOf(received))
            }
        }
        if (asyncGen) {
            // async generator delegation: the driver awaits the result and resumes the frame with it (see resumeFrame)
            f.delegAwait = mode
            return Suspended(res, true)
        }
        return handleDelegateResult(f, res, mode)
    }
    private fun handleDelegateResult(f: Frame, res: Any?, mode: Int): Any? {
        if (res !is JSObject) { f.delegate = null; throw realm.typeError("Iterator result ${JS.toStringSafe(res)} is not an object") }
        if (JS.toBoolean(res.get("done", res))) {
            f.delegate = null
            val v = res.get("value", res)
            if (mode == 2) return DelegateReturn(v)
            return v
        }
        return Suspended(if (isAsyncGeneratorFrame(f)) res.get("value", res) else RawIterResult(res), false)
    }

    // ================================================================== async functions
    private fun startAsync(f: Frame): Any? {
        val cap = realm.newPromiseCapability()
        asyncStep(f, cap, 0, Undefined, first = true)
        return cap.promise
    }

    /** Drive an async function: run until await/completion. */
    fun asyncStep(f: Frame, cap: PromiseCapability, mode: Int, value: Any?, first: Boolean = false) {
        try {
            val r = if (first) run(f) else resumeFrame(f, mode, value)
            if (r is Suspended) {
                realm.awaitValue(r.value, { v -> asyncStep(f, cap, 0, v) }, { e -> asyncStep(f, cap, 1, e) })
            } else cap.resolve(r)
        } catch (e: JSException) { cap.reject(e.value) }
    }
}

/** The slot of an import binding in the importing module's environment: a live view of the exporter's slot. */
class ImportRef(@JvmField val scope: Scope, @JvmField val slot: Int)

/** Implemented by typed arrays for fast indexed access. */
interface TypedArrayLike { fun getIndexed(i: Int): Any?; fun setIndexed(i: Int, v: Any?) }

object Ops {
    private val realm get() = Realm.current()

    fun add(a: Any?, b: Any?): Any? {
        if (a is String && b is String) { if (a.length + b.length > JS.MAX_STRING) throw realm.rangeError("Invalid string length"); return a + b }
        val pa = if (a is JSObject) JS.toPrimitive(a) else a
        val pb = if (b is JSObject) JS.toPrimitive(b) else b
        if (pa is String || pb is String) {
            if (pa is JSSymbol || pb is JSSymbol) throw realm.typeError("Cannot convert a Symbol value to a string")
            val sa = JS.toString(pa); val sb = JS.toString(pb)
            if (sa.length + sb.length > JS.MAX_STRING) throw realm.rangeError("Invalid string length")
            return sa + sb
        }
        val na = JS.toNumeric(pa); val nb = JS.toNumeric(pb)
        if (na is BigInteger && nb is BigInteger) return na.add(nb)
        if (na is BigInteger || nb is BigInteger) throw realm.typeError("Cannot mix BigInt and other types, use explicit conversions")
        return (na as Double) + (nb as Double)
    }

    fun arith(op: Int, a: Any?, b: Any?): Any? {
        if (a is Double && b is Double) {   // two numbers: integer results come from the shared boxes instead of a new Double each time
            when (op) {
                Op.BAND -> return Dbl.of(JS.toInt32(a) and JS.toInt32(b))
                Op.BOR -> return Dbl.of(JS.toInt32(a) or JS.toInt32(b))
                Op.BXOR -> return Dbl.of(JS.toInt32(a) xor JS.toInt32(b))
                Op.SHL -> return Dbl.of(JS.toInt32(a) shl (JS.toInt32(b) and 31))
                Op.SHR -> return Dbl.of(JS.toInt32(a) shr (JS.toInt32(b) and 31))
                Op.USHR -> { val r = (JS.toInt32(a).toLong() and 0xFFFFFFFFL) ushr (JS.toInt32(b) and 31); return if (r <= 1023L) Dbl.of(r.toInt()) else r.toDouble() }
                Op.MOD -> { val xi = a.toInt(); val yi = b.toInt(); if (xi.toDouble() == a && yi.toDouble() == b && xi > 0 && yi > 0) return Dbl.of(xi % yi) }
            }
        }
        val na = JS.toNumeric(a); val nb = JS.toNumeric(b)
        if (na is BigInteger || nb is BigInteger) {
            if (na !is BigInteger || nb !is BigInteger) throw realm.typeError("Cannot mix BigInt and other types, use explicit conversions")
            return when (op) {
                Op.SUB -> na.subtract(nb); Op.MUL -> na.multiply(nb)
                Op.DIV -> { if (nb.signum() == 0) throw realm.rangeError("Division by zero"); na.divide(nb) }
                Op.MOD -> { if (nb.signum() == 0) throw realm.rangeError("Division by zero"); na.rem(nb) }
                Op.EXP -> { if (nb.signum() < 0) throw realm.rangeError("Exponent must be non-negative"); na.pow(nb.toInt()) }
                Op.BAND -> na.and(nb); Op.BOR -> na.or(nb); Op.BXOR -> na.xor(nb)
                Op.SHL -> na.shiftLeft(nb.toInt()); Op.SHR -> na.shiftRight(nb.toInt())
                Op.USHR -> throw realm.typeError("BigInts have no unsigned right shift, use >> instead")
                else -> throw IllegalStateException()
            }
        }
        val x = na as Double; val y = nb as Double
        return when (op) {
            Op.SUB -> x - y; Op.MUL -> x * y; Op.DIV -> x / y
            Op.MOD -> if (y.isInfinite() && !x.isInfinite()) x else if (y == 0.0 || x.isInfinite() || x.isNaN() || y.isNaN()) Double.NaN else { val r = x % y; if (r == 0.0 && x < 0) -0.0 else r }
            Op.EXP -> if (y.isNaN() || ((x == 1.0 || x == -1.0) && y.isInfinite())) Double.NaN else x.pow(y)
            Op.BAND -> (JS.toInt32(x) and JS.toInt32(y)).toDouble()
            Op.BOR -> (JS.toInt32(x) or JS.toInt32(y)).toDouble()
            Op.BXOR -> (JS.toInt32(x) xor JS.toInt32(y)).toDouble()
            Op.SHL -> (JS.toInt32(x) shl (JS.toInt32(y) and 31)).toDouble()
            Op.SHR -> (JS.toInt32(x) shr (JS.toInt32(y) and 31)).toDouble()
            Op.USHR -> ((JS.toInt32(x).toLong() and 0xFFFFFFFFL) ushr (JS.toInt32(y) and 31)).toDouble()
            else -> throw IllegalStateException()
        }
    }

    /** Abstract relational comparison a < b: returns 1 true, 0 false, -1 undefined (NaN). */
    fun compare(a: Any?, b: Any?, leftFirst: Boolean): Int {
        val pa: Any?; val pb: Any?
        if (leftFirst) { pa = JS.toPrimitive(a, "number"); pb = JS.toPrimitive(b, "number") } else { pb = JS.toPrimitive(b, "number"); pa = JS.toPrimitive(a, "number") }
        if (pa is String && pb is String) return if (pa < pb) 1 else 0
        if (pa is BigInteger && pb is String) { val nb = JS.stringToBigInt(pb) ?: return -1; return if (pa < nb) 1 else 0 }
        if (pa is String && pb is BigInteger) { val na = JS.stringToBigInt(pa) ?: return -1; return if (na < pb) 1 else 0 }
        val na = JS.toNumeric(pa); val nb = JS.toNumeric(pb)
        if (na is Double && nb is Double) { if (na.isNaN() || nb.isNaN()) return -1; return if (na < nb) 1 else 0 }
        if (na is BigInteger && nb is BigInteger) return if (na < nb) 1 else 0
        val x = if (na is BigInteger) java.math.BigDecimal(na) else { val d = na as Double; if (d.isNaN()) return -1; if (d.isInfinite()) return if (d < 0) 1 else 0; java.math.BigDecimal(d) }
        val y = if (nb is BigInteger) java.math.BigDecimal(nb) else { val d = nb as Double; if (d.isNaN()) return -1; if (d.isInfinite()) return if (d > 0) 1 else 0; java.math.BigDecimal(d) }
        return if (x < y) 1 else 0
    }
}
