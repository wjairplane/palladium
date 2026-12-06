package app.palladium.engine.page

import app.palladium.engine.dom.Document
import app.palladium.engine.js.*
import app.palladium.engine.js.dom.DomBindings
import app.palladium.engine.js.dom.EventObj
import app.palladium.engine.js.dom.NetApis
import app.palladium.engine.js.dom.StructuredClone
import app.palladium.engine.js.dom.WebApis
import app.palladium.engine.layout.UrlUtil
import app.palladium.engine.net.BlobStore
import app.palladium.engine.net.Charsets
import app.palladium.engine.net.Request
import app.palladium.engine.net.Response
import java.util.PriorityQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** See NOTES-workers.md. */
internal object WorkerLimits {
    /** Live workers in one frame tree; the next `new Worker` gets an `error` event instead. */
    const val MAX_PER_PAGE = 8
    /** Tasks of one worker that ran into their time budget before the worker is stopped. */
    const val MAX_STRIKES = 10
    /**
     * A worker's task may run this many times the page's budget (30 s for 5 s) of its own running time: while it lets the page's tasks in
     * (see WorkerRunner.yieldToPage) the clock waits. The page's tasks have the page budget because they hold the thread; a worker's
     * computation (reCAPTCHA's takes seconds) shares it.
     */
    const val BUDGET_FACTOR = 6
    /** Per slice of a worker's running, how long the other tasks may take before the worker goes on. */
    const val YIELD_MS = 120L
    /** Messages a worker may be sent before its script has run (then it is stopped). */
    const val MAX_EARLY = 5000
    const val MAX_CONSOLE_LINES = 200
    const val MAX_ERROR_LINES = 20
    /** `importScripts` blocks the shared script thread while it downloads: it gives up after this long. */
    const val IMPORT_TIMEOUT_MS = 10_000L
}

/**
 * Moves a `MessagePort` of realm [from] to realm [to] (a frame, a worker): a port of [to] takes its place, the old one forwarding both
 * ways (messages are cloned into the realm they go to). Both realms run on the one script thread.
 */
internal object Ports {
    fun transfer(from: Realm, to: Realm, port: JSObject): Any? {
        val ctor = to.global.get("MessageChannel", to.global) as? JSObject ?: return JSNull
        val ch = to.construct(ctor, emptyArray()) as JSObject
        val p2 = ch.get("port1", ch) as? JSObject ?: return JSNull
        val bridge = JSObject(to.objectProto, to.emptyShape)
        bridge.defineData("_deliver", to.native("_deliver", 1) { _, a, _ -> from.call(port.get("_peerDeliver", port), port, arrayOf(StructuredClone(to, from).clone(a.arg(0)))); Undefined }, PWC)
        to.call(p2.get("_link", p2), p2, arrayOf(bridge))
        from.call(port.get("_forward", port), port, arrayOf(from.native("forward", 1) { _, a, _ -> to.call(p2.get("_deliver", p2), p2, arrayOf(StructuredClone(from, to).clone(a.arg(0)))); Undefined }))
        return p2
    }
    fun isPort(v: Any?) = v is JSObject && JS.isCallable(v.get("_forward", v))

    /** The `transfer` of a `postMessage(msg, transfer)` / `postMessage(msg, { transfer })` call, as a list. */
    fun transferList(v: Any?): List<Any?> {
        val arr = when { v is JSArray -> v; v is JSObject && v !is JSFunctionBase -> v.get("transfer", v) as? JSArray; else -> null } ?: return emptyList()
        return arr.dense.toList()
    }
    /** After a message was cloned: the ArrayBuffers in [transfer] are gone from the sender, ports become ports of [to]. Returns the new ports. */
    fun finishTransfer(from: Realm, to: Realm, transfer: List<Any?>): List<Any?> {
        val ports = ArrayList<Any?>()
        for (t in transfer) when {
            t is JSArrayBuffer -> { t.data = ByteArray(0); t.detached = true }
            isPort(t) -> ports.add(transfer(from, to, t as JSObject))
        }
        return ports
    }
}

/** The dedicated workers made by one window's scripts. Owned by that window's [ScriptRunner]; they all stop with it. */
internal class WorkerSet(val owner: ScriptRunner, val page: Page) {
    private val workers = ConcurrentHashMap<Int, WorkerRunner>()
    private var nextId = 1
    @Volatile var created = 0; @Volatile var ended = 0
    val live: Int get() = workers.size

    /** `new Worker(url)` from a script of this window ([cb] is the JS function that receives the worker's events in the creating realm). Script thread. Returns the worker's id. */
    fun create(parent: Realm, url: String, name: String, module: Boolean, cb: Any?): Int {
        val creator = page.origin()
        val target = when {
            url.startsWith("data:", true) -> "null"
            url.startsWith("blob:", true) -> BlobStore.originOf(url) ?: "null"
            url.startsWith("http:", true) || url.startsWith("https:", true) -> FrameSet.originOfUrl(url)
            else -> "!"
        }
        if (target == "!" || (target != "null" || !url.startsWith("data:", true)) && target != creator)
            throw JSException(parent.construct(parent.global.get("DOMException", parent.global) as JSObject, arrayOf("Failed to construct 'Worker': Script at '${url.take(200)}' cannot be accessed from origin '$creator'.", "SecurityError")))
        val id = nextId++
        // A blob: URL is resolved to its data when the Worker is constructed (as in Chrome): the page may revoke it right away.
        val blob = if (url.startsWith("blob:", true)) page.http.blobs.response(url) else null
        val w = WorkerRunner(id, this, parent, cb, url, name, module, blob)
        created++
        val top = page.topPage.workerCount
        if (top.incrementAndGet() > WorkerLimits.MAX_PER_PAGE) {
            top.decrementAndGet()
            page.platform.log("workers: #$id $url refused (the page already has ${WorkerLimits.MAX_PER_PAGE} workers)")
            w.failToStart()
            return id
        }
        workers[id] = w
        w.counted = true
        val t0 = System.nanoTime()
        w.start()
        page.platform.log("workers: #$id started $url${if (module) " (module)" else ""}, ${top.get()} live in this page (realm setup ${(System.nanoTime() - t0) / 1_000_000} ms)")
        return id
    }
    fun get(id: Int): WorkerRunner? = workers[id]
    internal fun forget(w: WorkerRunner) { if (workers.remove(w.id, w)) ended++ }
    fun terminateAll(reason: String) { for (w in workers.values.toList()) w.terminate(reason) }
    /** The page is visible again: what waited for it runs. */
    fun resume() { for (w in workers.values) w.resume() }
    fun summary(): String? = if (created == 0) null else "$created workers" + if (live > 0) " ($live live)" else ""
}

/**
 * One dedicated worker: its own realm (no DOM) on the page's shared script thread. Its tasks (a message, a timer, the script itself) are
 * ordinary tasks of the page's executor, so they interleave with the page's own; each has a time budget and a worker whose tasks keep running
 * into it is stopped. Everything here that touches the realm runs on that thread.
 */
internal class WorkerRunner(
    val id: Int, private val set: WorkerSet, private val parentRealm: Realm, private val cb: Any?,
    val url: String, private val name: String, private val module: Boolean,
    /** The main script's data when [url] is a `blob:` URL, taken when the worker was constructed (the URL may be revoked since). */
    @Volatile private var blobResponse: Response? = null,
) {
    private val owner = set.owner
    private val page = set.page
    private val executor = owner.sharedExecutor
    @Volatile var stopped = false; private set
    @Volatile private var closing = false
    internal var counted = false
    private var r: Realm? = null
    private var host: DomBindings.Host? = null
    private var ready = false
    private val early = ArrayList<() -> Unit>()
    private val held = ArrayList<Pair<String, () -> Unit>>()
    /** A task of this worker is running (maybe waiting inside [yieldToPage]): its other tasks wait for it, in order. */
    private var busy = false
    private var yielding = false
    private val deferred = ArrayList<Triple<String, Long, () -> Unit>>()
    private val futures = java.util.concurrent.CopyOnWriteArrayList<Future<*>>()
    private val epoch = System.nanoTime()
    private var strikes = 0
    private var errors = 0
    private var consoleLines = 0
    private var tasks = 0; private var busyNanos = 0L; private var msgIn = 0; private var msgOut = 0
    private val modCache = ConcurrentHashMap<String, Mod>()
    private val scriptBase get() = url

    // ---- timers (script thread)
    private class Timer(val id: Int, val at: Long, val seq: Long, val fn: Any?, val args: Array<Any?>, val interval: Long?, val nesting: Int)
    private val timers = PriorityQueue<Timer>(compareBy<Timer>({ it.at }, { it.seq }))
    private val pending = HashSet<Int>()
    private var nextTimer = 1; private var seq = 0L; private var nesting = 0
    @Volatile private var pump: ScheduledFuture<*>? = null
    private var pumpAt = Long.MAX_VALUE
    private fun time() = (System.nanoTime() - epoch) / 1_000_000

    private val taskBudget get() = (page.scriptBudgetMs * WorkerLimits.BUDGET_FACTOR / (if (page.thirdParty) 2 else 1)).coerceAtLeast(1L)
    private val scriptBudget get() = taskBudget
    private fun log(s: String) { if (TRACE) System.err.println("DEBUG " + (System.currentTimeMillis() % 1000000) + " workers #$id $s"); page.platform.log("workers: #$id $s") }

    // ------------------------------------------------------------------ start
    /** Makes the realm and starts fetching the script. Script thread (the creating page's task). */
    fun start() {
        val realm = setupRealm()
        r = realm
        try { futures.add(page.submitFetch { loadMain() }) } catch (e: RejectedExecutionException) { terminate("page closing") }
    }
    /** No worker could be made (too many): the Worker object gets an `error` event, as for a script that failed to load. */
    fun failToStart() { stopped = true; toParent(arrayOf("error", JSNull, JSNull, "", "", 0.0, 0.0)) }

    private fun loadMain() {
        try {
            if (module) { val ok = fetchGraph(url); blobResponse = null; if (!ok) { fail("module script failed to load"); return } }
            else {
                val text = fetchText(url)
                blobResponse = null
                post("script", scriptBudget) { runClassicMain(text) }
                return
            }
            post("module", scriptBudget) { runModuleMain() }
        } catch (e: Throwable) { if (!stopped) fail("script failed to load: ${e.message ?: e.javaClass.simpleName}") }
    }
    private fun fail(why: String) {
        if (stopped) return
        log(why + " $url")
        toParent(arrayOf("error", JSNull, JSNull, "", "", 0.0, 0.0))
        terminate("load failed")
    }

    private fun fetchText(abs: String, resolved: Response? = null): String = page.fetchingNow {
        val resp = resolved ?: (if (abs == url) blobResponse else null) ?: page.http.fetch(Request(abs, headers = mapOf("Accept" to "*/*"), referrer = page.url, mode = "same-origin", destination = "worker", referrerPolicy = page.referrerPolicy))
        if (!resp.ok) throw java.io.IOException("HTTP ${resp.status}")
        Charsets.decode(resp.body, resp.contentType.ifEmpty { "text/javascript" })
    }

    private fun runClassicMain(text: String) {
        val realm = r ?: return
        realm.runScript(text, url)
        scriptDone()
    }
    private fun scriptDone() {
        ready = true
        val msgs = ArrayList(early); early.clear()
        for (m in msgs) post("message", taskBudget, m)
    }

    // ------------------------------------------------------------------ the realm
    private fun setupRealm(): Realm {
        val realm = Realm()
        realm.errorReporter = { reportUncaught(it) }
        realm.internalErrorReporter = { log("engine error: ${it.javaClass.simpleName}: ${it.message}") }
        realm.onUnhandledRejection = { _, reason -> unhandledRejection(reason) }
        realm.currentTimeMillis = { System.currentTimeMillis().toDouble() }
        realm.nowMillis = { (System.nanoTime() - epoch) / 1e6 }
        realm.throttle = Page.scriptThrottle
        val base = realm.global.ownKeys().toHashSet()
        // The DOM-free parts of the page's Web APIs are installed the way the window gets them, on a document nobody sees; what a worker
        // does not have is removed again below, so the scope has the names of a DedicatedWorkerGlobalScope and nothing of a window.
        val doc = Document()
        doc.url = if (url.startsWith("blob:", true)) page.doc.url else url   // its origin and the base of relative URLs for fetch/XHR
        val h = realm.let { DomBindings.install(it, doc, app.palladium.engine.js.dom.NoLayout) }
        host = h
        h.log = { page.platform.log("workers: #$id js: $it") }
        WebApis.install(realm, doc, h, page.http.storage, page.sessionStorage)
        val live = page.liveScripts
        if (live) NetApis.install(realm, doc, h, page.http, page.referrer, { page.referrerPolicy },
            background = { t -> try { futures.removeIf { it.isDone }; futures.add(page.submitFetch(t)); true } catch (e: RejectedExecutionException) { false } },
            post = { t -> post("fetch", taskBudget, t) })
        else NetApis.install(realm, doc, h, page.http, page.referrer, { page.referrerPolicy })
        for (k in realm.global.ownKeys()) if (k is String && k !in base && k !in KEEP) realm.global.delete(k)
        installScope(realm)
        realm.modules.host = moduleHost
        return realm
    }

    private fun installScope(realm: Realm) = with(realm) {
        JsShell.installConsole(realm) { console(it) }
        global.delete("print")
        fun str(v: Any?) = JS.toStringSafe(v)
        // timers
        fun add(repeat: Boolean) = { _: Any?, a: Array<Any?>, _2: Any? ->
            val fn = a.arg(0)
            var delay = JS.toNumber(a.arg(1)).let { if (it.isNaN()) 0.0 else it }.coerceIn(0.0, 2147483647.0).toLong()
            val level = nesting + 1
            if (level > 5 && delay < 4) delay = 4
            val tid = nextTimer++
            if (TRACE && delay >= 500) log("timer: ${if (repeat) "interval" else "timeout"} $delay ms set at ${vm.jsStack(5).joinToString(" < ") { l -> l.fn + " " + l.file.takeLast(24) + ":" + l.line + ":" + l.col }}")
            pending.add(tid)
            timers.add(Timer(tid, time() + delay, seq++, fn, if (a.size > 2) a.copyOfRange(2, a.size) else emptyArray(), if (repeat) maxOf(delay, 4L) else null, level))
            if (timers.size > 512 && timers.size > 3 * pending.size) timers.removeIf { it.id !in pending }
            rearm()
            tid.toDouble()
        }
        method(global, "setTimeout", 2, add(false))
        method(global, "setInterval", 2, add(true))
        for (n in listOf("clearTimeout", "clearInterval")) method(global, n, 1) { _, a, _ -> if (a.arg(0) is Double) pending.remove(JS.toNumber(a.arg(0)).toInt()); Undefined }
        method(global, "structuredClone", 1) { _, a, _ -> StructuredClone(this, this).clone(a.arg(0)) }
        // what the scope prelude needs from the host
        val s = JSObject(objectProto)
        s.defineData("url", url, PWEC); s.defineData("name", name, PWEC); s.defineData("module", module, PWEC)
        s.defineData("origin", if (url.startsWith("data:", true)) "null" else page.origin(), PWEC)
        s.defineData("secure", url.startsWith("https:", true) || url.startsWith("blob:https:", true) || page.origin().startsWith("http://127.0.0.1") || page.origin().startsWith("http://localhost"), PWEC)
        s.defineData("nav", navigatorSnapshot(realm), PWEC)
        method(s, "post", 1) { _, a, _ -> postToParent(a.arg(0), a.arg(1), a); Undefined }
        method(s, "close", 0) { _, _, _ -> closing = true; terminateSoon("close()"); Undefined }
        method(s, "importScripts", 0) { _, a, _ -> importScripts(a); Undefined }
        global.defineData("__wscope", s, PWC)
        val src = WorkerRunner::class.java.getResourceAsStream("/app/palladium/worker-scope-prelude.js")?.use { String(it.readBytes(), kotlin.text.Charsets.UTF_8) }
        if (src != null) isolate { evalScript(src, "worker-scope-prelude.js") }
    }

    /** The window's `navigator`, as plain data in the worker's realm (a WorkerNavigator shows the same user agent, languages and platform). */
    private fun navigatorSnapshot(realm: Realm): JSObject {
        val out = JSObject(realm.objectProto)
        val nav = parentRealm.global.get("navigator", parentRealm.global) as? JSObject ?: return out
        val cl = StructuredClone(parentRealm, realm)
        for (k in listOf("userAgent", "language", "languages", "platform", "cookieEnabled", "onLine", "webdriver", "hardwareConcurrency", "appVersion", "appName", "product", "vendor", "deviceMemory", "doNotTrack")) {
            val v = try { nav.get(k, nav) } catch (e: JSException) { Undefined }
            if (v !== Undefined) try { out.defineData(k, cl.clone(v), PWEC) } catch (e: JSException) {}
        }
        try {
            val uad = nav.get("userAgentData", nav) as? JSObject
            val tj = uad?.get("toJSON", uad)
            if (uad != null && JS.isCallable(tj)) out.defineData("userAgentData", cl.clone(parentRealm.call(tj, uad, emptyArray())), PWEC)
        } catch (e: JSException) {}
        return out
    }

    private fun console(line: String) {
        if (TRACE) System.err.println("DEBUG " + (System.currentTimeMillis() % 1000000) + " console: " + line.take(300))
        if (++consoleLines > WorkerLimits.MAX_CONSOLE_LINES) { if (consoleLines == WorkerLimits.MAX_CONSOLE_LINES + 1) log("console: (more console output not shown)"); return }
        page.platform.log("console: [worker #$id] " + if (line.length > 1500) line.take(1500) + "..." else line)
    }

    private fun importScripts(a: Array<Any?>) {
        val realm = r ?: return
        if (module) throw realm.typeError("Module scripts don't support importScripts().")
        for (u in a) {
            val abs = try { UrlUtil.resolve(if (url.startsWith("blob:", true) || url.startsWith("data:", true)) page.doc.url else url, JS.toStringSafe(u)) } catch (e: Exception) { throw realm.syntaxError("Failed to execute 'importScripts' on 'WorkerGlobalScope': The URL '${JS.toStringSafe(u)}' is invalid.") }
            val t0 = System.nanoTime()
            // a blob: URL names its data at the call, not when the download gets its turn on the pool
            val blob = if (abs.startsWith("blob:", true)) page.http.blobs.response(abs) else null
            val text = try {
                val f = page.submitFetch { fetchText(abs, blob) }
                futures.add(f)
                f.get(WorkerLimits.IMPORT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (e: Exception) {
                if (stopped) throw ScriptTerminated("worker stopped")
                throw JSException(realm.construct(realm.global.get("DOMException", realm.global) as JSObject, arrayOf("Failed to execute 'importScripts' on 'WorkerGlobalScope': The script at '${abs.take(200)}' failed to load.", "NetworkError")))
            } finally { realm.excludeTime(System.nanoTime() - t0) }
            realm.evalScript(text, abs)
        }
    }

    // ------------------------------------------------------------------ messages
    /** The window's `worker.postMessage(data, transfer)`. Script thread, in the sender's task. */
    fun receive(from: Realm, data: Any?, transferArg: Any?) {
        val realm = r ?: return
        if (stopped) return
        val transfer = Ports.transferList(transferArg)
        val cloned = StructuredClone(from, realm).clone(data)
        val ports = Ports.finishTransfer(from, realm, transfer)
        msgIn++
        if (TRACE) log("<- " + traceOf(realm, cloned))
        val task = { dispatchMessage(cloned, ports) }
        if (!ready) { if (early.size >= WorkerLimits.MAX_EARLY) { terminate("too many messages before its script ran"); return }; early.add(task) }
        else post("message", taskBudget, task)
    }
    private fun dispatchMessage(data: Any?, ports: List<Any?>) {
        val realm = r ?: return; val h = host ?: return
        fun fire(type: String) {
            val init = JSObject(realm.objectProto)
            init.defineData("data", data, PWEC); init.defineData("ports", realm.newArray(ports), PWEC); init.defineData("origin", "", PWEC)
            val ev = (realm.construct(realm.global.get("MessageEvent", realm.global) as JSObject, arrayOf(type, init)) as EventObj).also { it.trusted = true }
            realm.isolate { h.hub.dispatch(realm.global, ev) }
        }
        fire("message")
    }

    /** The worker's `postMessage(data, transfer)`. In the worker's task. */
    private fun postToParent(data: Any?, transferArg: Any?, a: Array<Any?>) {
        val realm = r ?: return
        if (stopped || closing) return
        val transfer = Ports.transferList(transferArg)
        val cloned = StructuredClone(realm, parentRealm).clone(data)
        val ports = Ports.finishTransfer(realm, parentRealm, transfer)
        msgOut++
        if (TRACE) log("-> " + traceOf(parentRealm, cloned))
        toParent(arrayOf("message", cloned, parentRealm.newArray(ports)))
    }

    /** Hands [args] to the Worker object's event callback, as a task of the creating window. */
    private fun toParent(args: Array<Any?>) {
        owner.runEvent {
            if (stopped && args[0] != "error") return@runEvent
            owner.currentRealm()?.let { pr -> pr.call(cb, Undefined, args) }
        }
    }

    // ------------------------------------------------------------------ tasks
    /** Queue [body] as a task of the shared executor; kept while the page is hidden. */
    private fun post(what: String, ms: Long, body: () -> Unit) {
        if (stopped) return
        try { executor.execute { run(what, ms, body) } } catch (e: RejectedExecutionException) {}
    }
    private fun run(what: String, ms: Long, body: () -> Unit) {
        if (stopped) return
        if (!page.scriptsVisible) { held.add(what to body); return }
        if (busy) { deferred.add(Triple(what, ms, body)); return }   // reached from [yieldToPage]: runs after the task that is in progress
        busy = true
        val tt0 = System.nanoTime()
        try { guarded(what, ms, body) } finally { busy = false; if (TRACE) log("task $what: ${(System.nanoTime() - tt0) / 1_000_000} ms") }
        if (!stopped) {
            rearm()
            if (deferred.isNotEmpty()) { val l = ArrayList(deferred); deferred.clear(); for ((w, m, b) in l) post(w, m, b) }
        }
    }
    fun resume() {
        try { executor.execute { val l = ArrayList(held); held.clear(); for ((w, b) in l) run(w, taskBudget, b); rearm() } } catch (e: RejectedExecutionException) {}
    }
    private fun guarded(what: String, ms: Long, body: () -> Unit) {
        val realm = r ?: return
        val prev = Realm.enter(realm)
        val t0 = System.nanoTime()
        tasks++
        realm.sliceHook = { yieldToPage(realm) }
        realm.setBudget(ms)
        if (OP_PROFILE) OpProfile.worker = true
        try { body(); if (!stopped) { realm.runMicrotasks(); realm.promiseOps.checkUnhandled() } }
        catch (e: JSException) { realm.reportError(e.value) }
        catch (e: ScriptTerminated) {
            if (!stopped) {
                strikes++
                log("$what: ${e.message} [${(System.nanoTime() - t0) / 1_000_000} ms, strike $strikes]")
                if (strikes >= WorkerLimits.MAX_STRIKES) terminate("its tasks keep running too long")
            }
        }
        catch (e: StackOverflowError) { log("$what: stack overflow") }
        catch (e: OutOfMemoryError) { terminate("out of memory"); owner.workerOutOfMemory() }
        catch (e: Throwable) { if (!stopped) log("engine error in $what: ${e.javaClass.simpleName}: ${e.message}") }
        finally {
            if (OP_PROFILE) OpProfile.worker = false
            realm.clearBudget(); Realm.leave(prev)
            busyNanos += System.nanoTime() - t0
            try { realm.vm.scrubPools() } catch (e: Throwable) {}
        }
    }

    /**
     * The worker's script has run a slice: the tasks that are due on the shared script thread (the page's clicks and timers, other workers, this
     * worker's own messages and timers, which wait in [deferred]) run here, on top of this one, for at most [WorkerLimits.YIELD_MS]. Without this a
     * long computation would hold the page's thread for its whole run (reCAPTCHA's: seconds) and the page would not answer a tap meanwhile.
     */
    private fun yieldToPage(realm: Realm) {
        if (yielding || stopped) return
        yielding = true
        val t0 = System.nanoTime()
        try {
            val q = executor.queue
            while (!stopped && (System.nanoTime() - t0) / 1_000_000 < WorkerLimits.YIELD_MS) {
                val job = q.poll() ?: break
                job.run()
            }
        } finally { yielding = false; realm.pauseBudget(System.nanoTime() - t0) }
    }

    private fun rearm() {
        if (stopped) return
        var head = timers.peek()
        while (head != null && head.id !in pending) { timers.poll(); head = timers.peek() }
        if (head == null) return
        val now = time()
        val at = maxOf(head.at, now)
        if (pump != null && pumpAt <= at) return
        pump?.cancel(false); pumpAt = at
        try { pump = executor.schedule({ pump = null; pumpAt = Long.MAX_VALUE; tick() }, at - now, TimeUnit.MILLISECONDS) } catch (e: RejectedExecutionException) {}
    }
    private fun tick() {
        if (stopped) return
        if (!page.scriptsVisible) return   // resume() re-arms
        var t = timers.peek()
        while (t != null && t.id !in pending) { timers.poll(); t = timers.peek() }
        if (t == null) return
        if (t.at > time()) { rearm(); return }
        timers.poll()
        if (t.interval != null) timers.add(Timer(t.id, maxOf(time(), t.at) + t.interval, seq++, t.fn, t.args, t.interval, t.nesting)) else pending.remove(t.id)
        val fn = t.fn; val args = t.args
        val realm = r ?: return
        val prevNesting = nesting; nesting = t.nesting
        try { run("timer", taskBudget) { if (JS.isCallable(fn)) realm.call(fn, Undefined, args) else if (fn is String) realm.evalScript(fn, "timer-string") } }
        finally { nesting = prevNesting }
    }

    // ------------------------------------------------------------------ errors
    private var inErrorEvent = false
    private fun reportUncaught(v: Any?) {
        val realm = r ?: return; val h = host ?: return
        errors++
        val trace = (v as? JSError)?.trace ?: emptyList()
        val top = trace.firstOrNull()
        val msg = JSException.describe(v)
        if (errors <= WorkerLimits.MAX_ERROR_LINES) log("js error: $msg" + (if (top != null) " (${top.file.take(100)}:${top.line}:${top.col})" else "") + trace.drop(1).take(3).joinToString("") { "\n    at ${if (it.fn.isEmpty()) it.file.take(100) else it.fn} (${it.file.take(100)}:${it.line}:${it.col})" })
        if (inErrorEvent || stopped) return
        inErrorEvent = true
        try {
            val ev = h.hub.create("error", bubbles = false, cancelable = true, kind = "ErrorEvent")
            val file = top?.file ?: url; val line = (top?.line ?: 0).toDouble(); val col = (top?.col ?: 0).toDouble()
            ev.defineData("message", "Uncaught $msg", PWEC); ev.defineData("filename", file, PWEC); ev.defineData("lineno", line, PWEC)
            ev.defineData("colno", col, PWEC); ev.defineData("error", v, PWEC)
            ev.handlerArgs = arrayOf("Uncaught $msg", file, line, col, v)
            realm.isolate { h.hub.dispatch(realm.global, ev) }
            // not handled in the worker: the Worker object in the page gets an `error` event (message and position; the error object itself stays in the worker)
            if (!ev.defaultPrevented) toParent(arrayOf("error", JSNull, JSNull, "Uncaught $msg", file, line, col))
        } finally { inErrorEvent = false }
    }
    private fun unhandledRejection(reason: Any?) {
        errors++
        if (errors <= WorkerLimits.MAX_ERROR_LINES) log("js unhandled rejection: ${JSException.describe(reason)}")
        val realm = r ?: return; val h = host ?: return
        if (inErrorEvent || stopped) return
        inErrorEvent = true
        try {
            val ev = h.hub.create("unhandledrejection", bubbles = false, cancelable = true, kind = "PromiseRejectionEvent")
            ev.defineData("reason", reason, PWEC)
            realm.isolate { h.hub.dispatch(realm.global, ev) }
        } finally { inErrorEvent = false }
    }

    // ------------------------------------------------------------------ module workers
    private class Mod(val fc: FunctionCode?, val error: String?, val parseError: SyntaxErrorEx?)
    private fun resolveSpec(spec: String, referrer: String): String? {
        val ok = spec.startsWith("/") || spec.startsWith("./") || spec.startsWith("../") || Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:").containsMatchIn(spec)
        return if (ok) UrlUtil.resolve(referrer, spec) else null
    }
    /** Pool thread: downloads and compiles [root] and everything it imports into [modCache]. False if the root can't be had. */
    private fun fetchGraph(root: String): Boolean {
        val queue = ArrayDeque<String>(); queue.add(root)
        while (queue.isNotEmpty() && !stopped) {
            val u = queue.removeFirst()
            if (modCache.containsKey(u)) continue
            val m = try {
                val text = fetchText(u)
                try { Mod(Modules.compile(text, u), null, null) } catch (e: SyntaxErrorEx) { Mod(null, null, e) } catch (e: IllegalStateException) { Mod(null, null, SyntaxErrorEx(e.message ?: "Syntax error", 0, 0)) }
            } catch (e: Exception) { Mod(null, e.message ?: "failed", null) }
            modCache[u] = m
            m.fc?.module?.requests?.forEach { spec -> resolveSpec(spec, u)?.let { queue.add(it) } }
        }
        return modCache[root]?.error == null
    }
    private class GraphFail(val value: Any?) : Exception()
    private fun build(realm: Realm, u: String, created: ArrayList<ModuleRecord>): ModuleRecord {
        realm.moduleMap[u]?.let { return it }
        val m = modCache[u] ?: throw GraphFail(realm.typeError("Failed to fetch module $u").value)
        if (m.error != null) throw GraphFail(realm.typeError("Failed to fetch dynamically imported module: $u (${m.error})").value)
        val fc = m.fc ?: throw GraphFail(m.parseError?.let { realm.syntaxErrorAt(it, u).value } ?: realm.syntaxError("module failed to compile").value)
        val rec = ModuleRecord(u, u, fc)
        realm.modules.register(rec); created.add(rec)
        val reqs = rec.info.requests
        for (i in reqs.indices) {
            val ru = resolveSpec(reqs[i], u) ?: throw GraphFail(realm.typeError("Failed to resolve module specifier '${reqs[i]}'. Relative references must start with either \"/\", \"./\", or \"../\".").value)
            rec.requested[i] = build(realm, ru, created)
        }
        return rec
    }
    private fun buildGraph(realm: Realm, u: String): ModuleRecord {
        val created = ArrayList<ModuleRecord>()
        try { return build(realm, u, created) } catch (e: Throwable) { for (m in created) realm.modules.unregister(m); throw e }
    }
    private fun runModuleMain() {
        val realm = r ?: return
        val rec = try { buildGraph(realm, url) } catch (g: GraphFail) { realm.reportError(g.value); toParent(arrayOf("error", JSNull, JSNull, "", "", 0.0, 0.0)); terminate("module failed"); return }
        realm.runModule(rec)
        scriptDone()
    }
    private val moduleHost = object : ModuleHost {
        override fun resolve(specifier: String, referrerUrl: String): String =
            resolveSpec(specifier, referrerUrl) ?: throw (r ?: Realm.current()).typeError("Failed to resolve module specifier '$specifier'. Relative references must start with either \"/\", \"./\", or \"../\".")
        override fun baseUrl(fileName: String) = if (Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:").containsMatchIn(fileName)) fileName else url
        override fun loadGraph(url: String, referrerUrl: String, done: (ModuleRecord?, Any?) -> Unit) {
            try {
                futures.add(page.submitFetch {
                    fetchGraph(url)
                    post("import()", scriptBudget) {
                        val realm = r
                        if (realm != null) {
                            var rec: ModuleRecord? = null; var err: Any? = null
                            try { rec = buildGraph(realm, url) } catch (g: GraphFail) { err = g.value }
                            done(rec, err)
                        }
                    }
                })
            } catch (e: RejectedExecutionException) {}
        }
    }

    // ------------------------------------------------------------------ ending
    /** `worker.terminate()`, the page leaving, the memory guard. Safe from any thread; what the realm held is let go on the script thread. */
    fun terminate(reason: String) {
        if (stopped) return
        stopped = true
        r?.interrupted = true
        pump?.cancel(false)
        for (f in futures) f.cancel(true)
        set.forget(this)
        if (counted) { counted = false; page.topPage.workerCount.decrementAndGet() }
        log("stopped ($reason): $tasks tasks, ${busyNanos / 1_000_000} ms busy, $msgIn messages in, $msgOut out, ${(System.nanoTime() - epoch) / 1_000_000} ms alive")
        try { executor.execute { timers.clear(); pending.clear(); early.clear(); held.clear(); r = null; host = null } } catch (e: RejectedExecutionException) {}
    }
    private fun terminateSoon(reason: String) { try { executor.execute { terminate(reason) } } catch (e: RejectedExecutionException) { terminate(reason) } }

    private fun traceOf(realm: Realm, v: Any?): String = try { (JsonBuiltins.stringify(realm, v, Undefined, Undefined) as? String ?: "undefined").let { if (it.length > 600) it.take(600) + "..." else it } } catch (e: Throwable) { "(not JSON: ${e.javaClass.simpleName})" }

    companion object {
        /** `-Dpalladium.workers.trace`: every message in and out is logged (diagnostics on the desktop). */
        val TRACE = System.getProperty("palladium.workers.trace") != null
        /** What a worker's global keeps of everything the page's Web APIs installed (the rest is window-only). */
        val KEEP = setOf(
            "EventTarget", "Event", "CustomEvent", "ErrorEvent", "PromiseRejectionEvent", "MessageEvent", "DOMException", "TextEncoder", "TextDecoder",
            "Blob", "File", "Headers", "FormData", "AbortSignal", "AbortController", "Request", "Response", "ProgressEvent", "XMLHttpRequest", "XMLHttpRequestEventTarget", "XMLHttpRequestUpload",
            "ReadableStream", "ReadableStreamDefaultReader", "ReadableStreamBYOBReader", "ReadableStreamDefaultController", "ReadableByteStreamController", "WritableStream", "WritableStreamDefaultWriter", "WritableStreamDefaultController", "TransformStream", "TransformStreamDefaultController", "CountQueuingStrategy", "ByteLengthQueuingStrategy", "TextEncoderStream", "TextDecoderStream",
            "fetch", "MessagePort", "MessageChannel", "URL", "URLSearchParams", "performance", "crypto", "Crypto", "SubtleCrypto", "CryptoKey", "btoa", "atob", "structuredClone", "reportError",
            "addEventListener", "removeEventListener", "dispatchEvent", "console", "setTimeout", "setInterval", "clearTimeout", "clearInterval", "queueMicrotask",
        )
    }
}
