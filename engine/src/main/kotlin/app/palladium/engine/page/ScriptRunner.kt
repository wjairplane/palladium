package app.palladium.engine.page

import app.palladium.engine.dom.Element
import app.palladium.engine.dom.Node
import app.palladium.engine.js.*
import app.palladium.engine.js.dom.DomBindings
import app.palladium.engine.js.dom.NetApis
import app.palladium.engine.js.dom.WebApis
import app.palladium.engine.layout.UrlUtil
import app.palladium.engine.net.Charsets
import app.palladium.engine.net.Request
import java.util.PriorityQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs a page's classic `<script>`s (inline and external) in document order against its DOM, then runs timers
 * (setTimeout/setInterval/requestAnimationFrame). Everything happens on one dedicated thread with a large stack.
 *
 * Two clocks. A bare [Page] (tests, the desktop PNG tool) is deterministic: timers run on a virtual clock that jumps
 * straight to the next due time, for [Page.virtualTimerMs], and then nothing runs but click handlers. A [Page] with
 * [Page.liveScripts] (the browser's tabs) drains only what is due within [INITIAL_DRAIN_MS] after `load`, so first paint
 * is complete and repeatable, and then [startLive] hands the rest to a real-time loop on the same thread that fires
 * timers at wall-clock times until [shutdown]. `Date.now()` and `performance.now()` follow the same clock in both modes
 * (virtual jumps count as elapsed time). Page scripts run holding the page's monitor, so layout (also `@Synchronized`)
 * never sees the DOM mid-change. Page events (scroll, resize, media query changes, observer checks: see [PageLayout]) run
 * on the same thread under the same rules ([runEvent]). Still missing: modules, scripts inserted by document.write.
 */
class ScriptRunner(private val page: Page) {
    private class Timer(val id: Int, val at: Long, val seq: Long, val fn: Any?, val args: Array<Any?>, val interval: Long?, val nesting: Int) { var runs = 0 }
    private class Frame(val id: Int, val fn: Any?)

    private val SCRIPT_BUDGET_MS get() = page.scriptBudgetMs
    private val CALLBACK_BUDGET_MS get() = maxOf(page.scriptBudgetMs / 2, 1L)
    private val jsTypes = setOf("", "text/javascript", "application/javascript", "application/x-javascript", "text/ecmascript", "application/ecmascript")

    // Timer state: touched only on the script thread.
    private val timers = PriorityQueue<Timer>(compareBy<Timer>({ it.at }, { it.seq }))
    private val frames = ArrayList<Frame>()
    private var frameAt = -1L
    /** Ids of timers and frame callbacks that haven't fired or been cleared (intervals stay until cleared). */
    private val pending = HashSet<Int>()
    private var nextId = 1
    private var seq = 0L
    private var nesting = 0
    private var vnow = 0L          // virtual timeline, ms
    private var skippedMs = 0L     // virtual time that passed without real time passing
    private val epoch = System.nanoTime()
    private val wallStart = System.currentTimeMillis()
    private var seenVersion = 0
    private var dirtyPending = false   // the page needs a redraw (throttled to one per frame)
    private var relayoutPending = false   // ... and a new layout, because the DOM changed
    private var horizon = 0L       // deterministic mode: how far virtual time may run; only load and clicks move it
    /** Event tasks that arrived while the page was hidden; run when it shows again (each kind is coalesced at its source). */
    private val held = ArrayList<() -> Unit>()
    /** Tasks page scripts themselves queued (observer checks after a DOM change): they run right after the current callback, before the next timer. */
    private val soon = ArrayDeque<() -> Unit>()
    private var inSoon = false
    private var scriptThread: Thread? = null
    private var lastInvalidate = Long.MIN_VALUE / 2
    private var pump: ScheduledFuture<*>? = null
    private var loadDeadline = 0L  // nanoTime by which the page's initial scripts must all be done; 0 = none

    @Volatile private var live = false
    @Volatile private var visible = true
    @Volatile private var stopped = false
    @Volatile private var hasPending = false
    @Volatile private var realm: Realm? = null
    private var host: DomBindings.Host? = null
    /** True while the page still has timers or animation frames waiting. */
    val busy: Boolean get() = !stopped && hasPending
    /** Layout geometry, page environment and scroll/resize delivery for this page's scripts (see PageLayout). */
    val layoutBridge = PageLayout(page, postTask = { runEvent(it) }, repaint = { dirtyPending = true })

    /**
     * Run [task] (scroll, resize, media query change, observer check) on the script thread like an event callback: page monitor,
     * callback budget, microtasks, then [afterTask]. Does not wait. While the page is hidden the task waits for [setVisible].
     */
    fun runEvent(task: () -> Unit) {
        if (stopped) return
        if (Thread.currentThread() === scriptThread) { soon.add(task); return }
        try { executor.execute { if (visible) runTask(task) else held.add(task) } } catch (e: RejectedExecutionException) {}
    }
    private fun runTask(task: () -> Unit) { execTask(task); afterTask() }
    private fun execTask(task: () -> Unit) { val r = realm ?: return; guarded(CALLBACK_BUDGET_MS, "event") { task(); r.runMicrotasks() } }
    private fun runSoon() {
        if (inSoon) return
        inSoon = true
        try { while (!stopped) execTask(soon.removeFirstOrNull() ?: break) } finally { inSoon = false }
    }

    /**
     * After a task that came from outside (an event, a click): a live page reschedules its timers and asks for a redraw if the DOM
     * changed; a deterministic one runs the timers due before its horizon at once (see [horizon]) and marks the page dirty.
     */
    private fun afterTask() {
        runSoon()
        if (stopped) return
        if (page.liveScripts) { noteChanges(); rearm(); return }
        drainVirtual(horizon, virtualCallbacks(page.virtualTimerMs), 20)
        noteChanges()
        if (dirtyPending) { dirtyPending = false; page.scriptsChanged(relayoutPending); relayoutPending = false }
    }

    private val executor = ScheduledThreadPoolExecutor(1) { r -> Thread(null, r, "palladium-js", 64L * 1024 * 1024).also { it.isDaemon = true } }.also {
        it.removeOnCancelPolicy = true; it.setKeepAliveTime(30, TimeUnit.SECONDS); it.allowCoreThreadTimeOut(true)
    }

    private fun realNanos() = System.nanoTime() - epoch + skippedMs * 1_000_000
    private fun realMs() = realNanos() / 1_000_000
    private fun time() = if (live) realMs() else vnow

    /** Run the page's scripts, fire DOMContentLoaded/load, then run the first timers. All of it stops after [timeoutMs]. */
    fun run(timeoutMs: Long = 15000) {
        val root = page.doc.documentElement
        val scripts = if (root == null) emptyList() else (sequenceOf(root) + root.descendants()).filter { it.isHtml("script") && runnable(it) }.toList()
        if (scripts.isEmpty()) { stopped = true; executor.shutdown(); return }
        val end = System.nanoTime() + timeoutMs * 1_000_000
        loadDeadline = end
        submit(timeoutMs + 1000, onTimeout = { abort() }) { try { runAll(scripts) } finally { loadDeadline = 0 } }
        // what loading queued (first observer reports, which often start lazy loading) also runs before the first paint
        if (!stopped) submit(maxOf(0L, (end - System.nanoTime()) / 1_000_000) + 1000, onTimeout = { abort() }) {}
    }

    private fun <T> submit(timeoutMs: Long, onTimeout: () -> Unit = {}, task: () -> T): T? {
        val f = try { executor.submit<T> { try { task() } catch (e: Throwable) { if (!stopped) page.platform.log("js: $e"); throw e } } }
            catch (e: Throwable) { if (!stopped) page.platform.log("js: could not start script thread: $e"); return null }
        return try { f.get(timeoutMs, TimeUnit.MILLISECONDS) }
        catch (e: TimeoutException) { page.platform.log("js: still running after ${timeoutMs}ms, stopping it"); onTimeout(); null }
        catch (e: InterruptedException) { onTimeout(); Thread.currentThread().interrupt(); null }   // the load was cancelled (navigation)
        catch (e: Exception) { null }
    }

    /** Last resort for a script stuck somewhere that doesn't check the budget: kill the page's scripts and wait briefly. */
    private fun abort() { shutdown(); try { executor.awaitTermination(1, TimeUnit.SECONDS) } catch (e: InterruptedException) {} }

    /** Stops the page's scripts for good: timers, animation frames and whatever is running now. Safe from any thread. */
    fun shutdown() {
        stopped = true; live = false
        realm?.interrupted = true
        executor.shutdownNow()
    }

    /** Switch to real-time timers (see class comment). Called by the tab once the page is on screen. */
    fun startLive() {
        if (realm == null) return
        try { executor.execute {
            if (stopped) return@execute
            live = true
            if (vnow > realMs()) skippedMs += vnow - realMs()   // never let the clock run behind timers already due
            rearm()
        } } catch (e: RejectedExecutionException) {}
    }

    /** Timers, animation frames and page events wait while the page isn't visible (background tab, app in the background). */
    fun setVisible(v: Boolean) {
        visible = v
        try { executor.execute {
            if (visible && held.isNotEmpty()) { val tasks = ArrayList(held); held.clear(); for (t in tasks) runTask(t) }
            rearm()
        } } catch (e: RejectedExecutionException) {}
    }

    /**
     * Dispatch a click at [node] (or its nearest element). Returns true if a listener called preventDefault.
     * In a live page the caller is the UI thread, so the wait is bounded: if the script thread doesn't pick the click up within
     * [CLICK_QUEUE_MS] (a long timer callback is running) the click goes ahead without scripts; once picked up, the handler
     * gets [CLICK_BUDGET_MS] and is then stopped. A deterministic page waits longer, including for the timers the click starts.
     */
    fun dispatchClick(node: Node?): Boolean {
        val r = realm ?: return false
        val h = host ?: return false
        var n = node; while (n != null && n !is Element) n = n.parent
        val target = (n ?: return false)
        val claimed = AtomicBoolean()
        val budget = if (page.liveScripts) minOf(CALLBACK_BUDGET_MS, CLICK_BUDGET_MS) else CALLBACK_BUDGET_MS
        val f = try { executor.submit<Boolean> {
            if (!claimed.compareAndSet(false, true)) return@submit false
            var prevented = false
            guarded(budget, "click handler") {
                val ev = h.hub.create("click", bubbles = true, cancelable = true, kind = "MouseEvent")
                prevented = !h.hub.dispatch(h.wrap(target) as JSObject, ev)
                r.runMicrotasks()
            }
            if (!page.liveScripts) horizon = vnow + page.virtualTimerMs   // a click gives a deterministic page another stretch of virtual time
            afterTask()
            prevented
        } } catch (e: RejectedExecutionException) { return false }
        try { return f.get(if (page.liveScripts) CLICK_QUEUE_MS else 5000, TimeUnit.MILLISECONDS) } catch (e: TimeoutException) {} catch (e: Exception) { return false }
        if (claimed.compareAndSet(false, true)) { page.platform.log("js: page scripts busy, click handled without them"); return false }
        return try { f.get(if (page.liveScripts) budget + 500 else 10_000, TimeUnit.MILLISECONDS) }
        catch (e: TimeoutException) { page.platform.log("js: click handler still running, default action skipped"); true }
        catch (e: Exception) { false }
    }

    /** What the script thread is running now (a script's URL, "timer", "click handler"...): named in error lines. */
    private var task = ""

    /**
     * Run [body] on the script thread inside the page's monitor with a time budget; however it ends, the thread stays usable.
     * Any other exception (a Kotlin one: an engine bug) ends only this script or callback and is logged with where it happened.
     */
    private fun guarded(ms: Long, what: String, body: () -> Unit) {
        val r = realm ?: return
        if (stopped) return
        synchronized(page) {
            scriptThread = Thread.currentThread()
            val prev = Realm.enter(r)
            val prevTask = task; task = what
            val remaining = if (loadDeadline != 0L) maxOf((loadDeadline - System.nanoTime()) / 1_000_000, 1L) else Long.MAX_VALUE
            r.setBudget(minOf(ms, remaining))
            try { body() }
            catch (e: JSException) { r.reportError(e.value) }
            catch (e: ScriptTerminated) { if (!stopped) page.platform.log("js: $what: ${e.message}") }
            catch (e: StackOverflowError) { page.platform.log("js: $what: stack overflow") }
            catch (e: OutOfMemoryError) { outOfMemory(what) }
            catch (e: Throwable) { engineFault(e) }   // an engine bug must not kill the timer loop or the page
            finally { r.clearBudget(); Realm.leave(prev); task = prevTask }
        }
    }

    private fun engineFault(e: Throwable) { if (!stopped) page.platform.log("js: engine error in $task: ${describeFault(e)}") }

    /** Out of memory: the page's scripts are dropped from the app's heap rather than risking the whole app. */
    private fun outOfMemory(what: String) {
        stopped = true; live = false
        realm?.interrupted = true
        timers.clear(); frames.clear(); pending.clear(); held.clear(); soon.clear(); hasPending = false
        realm = null; host = null
        pump?.cancel(false); executor.shutdown()   // the idle thread ends; later tasks are refused
        page.platform.log("js: $what: out of memory, page scripts stopped")
    }

    private fun runnable(e: Element): Boolean {
        if (e.hasAttribute("nomodule")) return false
        val type = (e.getAttribute("type") ?: "").substringBefore(';').trim().lowercase()
        val lang = (e.getAttribute("language") ?: "").lowercase()
        return type in jsTypes && (lang.isEmpty() || lang.startsWith("javascript"))
    }

    private fun runAll(scripts: List<Element>) {
        val r = Realm()
        r.errorReporter = { page.platform.log("js error: " + JsShell.inspect(it, 0)) }
        r.internalErrorReporter = { engineFault(it) }
        r.currentTimeMillis = { Math.floor(wallStart + realNanos() / 1e6) }
        r.nowMillis = { realNanos() / 1e6 }   // performance.now, event and frame times: the timers' clock
        JsShell.installConsole(r) { page.platform.log("console: $it") }
        val h = DomBindings.install(r, page.doc, layoutBridge)
        realm = r; host = h
        WebApis.install(r, page.doc, h)
        NetApis.install(r, page.doc, h, page.http, page.referrer)
        installWindow(r)
        page.onRealmCreated?.invoke(r)
        for ((i, s) in scripts.withIndex()) {
            if (stopped) return
            if (loadDeadline != 0L && System.nanoTime() > loadDeadline) { page.platform.log("js: page took too long to load, skipping the remaining scripts"); break }
            val src = s.getAttribute("src")
            val (code, name) = if (src != null && src.isNotBlank()) fetch(UrlUtil.resolve(page.doc.url, src.trim())) ?: continue else s.textContent to "inline#${i + 1}"
            h.currentScript = s
            guarded(SCRIPT_BUDGET_MS, name) { r.runScript(code, name) }
            h.currentScript = null
        }
        fire(r, h, "DOMContentLoaded", target = h.wrap(page.doc) as JSObject, state = "interactive")
        fire(r, h, "load", target = r.global, state = "complete")
        if (page.liveScripts) drainVirtual(vnow + INITIAL_DRAIN_MS, 200, Int.MAX_VALUE)   // intervals carry on live afterwards
        else { horizon = vnow + page.virtualTimerMs; drainVirtual(horizon, virtualCallbacks(page.virtualTimerMs), 20) }
        runSoon()
        seenVersion = page.doc.version   // from here on, DOM changes ask for a redraw
    }

    private fun fire(r: Realm, h: DomBindings.Host, type: String, target: JSObject, state: String) {
        h.readyState = state
        guarded(SCRIPT_BUDGET_MS, type) {
            try { h.hub.dispatch(target, h.hub.create(type, bubbles = type == "DOMContentLoaded", cancelable = false)) } catch (e: JSException) { r.reportError(e.value) }
            r.runMicrotasks()
        }
    }

    private fun fetch(abs: String): Pair<String, String>? = try {
        val resp = page.http.fetch(Request(abs, headers = mapOf("Accept" to "*/*"), referrer = page.url))
        if (resp.ok) Charsets.decode(resp.body, resp.contentType.ifEmpty { "text/javascript" }) to abs else { page.platform.log("js fetch $abs: HTTP ${resp.status}"); null }
    } catch (e: Exception) { page.platform.log("js fetch $abs: $e"); null }

    private fun installWindow(r: Realm) = with(r) {
        /** setTimeout/setInterval: a timer nested more than 5 deep waits at least 4 ms, and intervals never go below 4 ms (as browsers do). */
        fun add(repeat: Boolean) = { _: Any?, a: Array<Any?>, _2: Any? ->
            val fn = a.arg(0)
            var delay = JS.toNumber(a.arg(1)).let { if (it.isNaN()) 0.0 else it }.coerceIn(0.0, 2147483647.0).toLong()
            val level = nesting + 1
            if (level > 5 && delay < 4) delay = 4
            val id = nextId++
            pending.add(id); hasPending = true
            timers.add(Timer(id, time() + delay, seq++, fn, if (a.size > 2) a.copyOfRange(2, a.size) else emptyArray(), if (repeat) maxOf(delay, 4L) else null, level))
            id.toDouble()
        }
        fun clear(a: Array<Any?>) { if (a.arg(0) is Double) pending.remove(JS.toNumber(a.arg(0)).toInt()); hasPending = pending.isNotEmpty() }
        method(global, "setTimeout", 2, add(false))
        method(global, "setInterval", 2, add(true))
        method(global, "requestAnimationFrame", 1) { _, a, _ ->
            val id = nextId++
            frames.add(Frame(id, a.arg(0))); pending.add(id); hasPending = true
            if (frameAt < 0) frameAt = time() + FRAME_MS
            id.toDouble()
        }
        method(global, "cancelAnimationFrame", 1) { _, a, _ -> clear(a); Undefined }
        for (n in listOf("clearTimeout", "clearInterval")) method(global, n, 1) { _, a, _ -> clear(a); Undefined }

        val loc = JSObject(objectProto)
        val u = try { java.net.URI(page.doc.url) } catch (e: Exception) { null }
        loc.defineData("href", page.doc.url, PWEC)
        loc.defineData("protocol", (u?.scheme ?: "about") + ":", PWEC)
        loc.defineData("host", u?.authority ?: "", PWEC)
        loc.defineData("hostname", u?.host ?: "", PWEC)
        loc.defineData("pathname", u?.rawPath?.ifEmpty { "/" } ?: "", PWEC)
        loc.defineData("search", u?.rawQuery?.let { "?$it" } ?: "", PWEC)
        loc.defineData("hash", u?.rawFragment?.let { "#$it" } ?: "", PWEC)
        loc.defineData("origin", if (u?.host != null) "${u.scheme}://${u.authority}" else "null", PWEC)
        method(loc, "toString", 0) { _, _, _ -> page.doc.url }   // `new URL(x, location)`, "" + location
        global.defineData("location", loc, PWC)
        (global.get("document", global) as? JSObject)?.defineData("location", loc, PWC)
        val nav = JSObject(objectProto)
        nav.defineData("userAgent", page.http.userAgent, PWEC)
        nav.defineData("language", "en-US", PWEC)
        nav.defineData("languages", newArray(listOf("en-US", "en")), PWEC)
        nav.defineData("platform", "Linux", PWEC)
        nav.defineData("cookieEnabled", false, PWEC)
        global.defineData("navigator", nav, PWC)
    }

    // ------------------------------------------------------------------ timers
    private fun virtualCallbacks(virtualMs: Long) = maxOf(500L, virtualMs / 2).toInt()

    private fun dropCancelled() { while (true) { val t = timers.peek() ?: break; if (t.id in pending) break; timers.poll() } }

    /** Run one timer callback (a cancelled one is skipped) and re-arm an interval. [maxRuns] bounds an interval in the virtual drain. */
    private fun runTimer(t: Timer, maxRuns: Int) {
        if (t.id !in pending) return
        val interval = t.interval
        if (interval == null) pending.remove(t.id)
        nesting = t.nesting
        guarded(CALLBACK_BUDGET_MS, "timer") {
            if (JS.isCallable(t.fn)) try { realm!!.call(t.fn, Undefined, t.args) } catch (e: JSException) { realm!!.reportError(e.value) }
            realm!!.runMicrotasks()
        }
        nesting = 0
        // Next run counts from the due time, but a page that fell behind runs once, not in a burst.
        if (interval != null && t.id in pending && ++t.runs < maxRuns) {
            val due = t.at + interval
            timers.add(Timer(t.id, if (due > time()) due else time() + interval, seq++, t.fn, t.args, interval, t.nesting + 1).also { it.runs = t.runs })
        } else if (interval != null) pending.remove(t.id)
        hasPending = pending.isNotEmpty()
    }

    /** One animation frame: every callback registered so far, with one timestamp; callbacks registered meanwhile wait for the next. */
    private fun runFrame() {
        val batch = ArrayList(frames); frames.clear(); frameAt = -1
        val stamp = realNanos() / 1e6   // = performance.now()
        for (f in batch) {
            if (!pending.remove(f.id) || stopped) continue
            guarded(CALLBACK_BUDGET_MS, "animation frame") {
                if (JS.isCallable(f.fn)) try { realm!!.call(f.fn, Undefined, arrayOf(stamp)) } catch (e: JSException) { realm!!.reportError(e.value) }
                realm!!.runMicrotasks()
            }
        }
        hasPending = pending.isNotEmpty()
    }

    /** Deterministic mode: run what's due up to virtual time [until] in order, jumping the clock to each due time. */
    private fun drainVirtual(until: Long, maxCallbacks: Int, maxRuns: Int) {
        val deadline = until
        var ran = 0
        while (!stopped) {
            runSoon()
            dropCancelled()
            val t = timers.peek()
            val tAt = t?.at ?: Long.MAX_VALUE
            val fAt = if (frameAt >= 0) frameAt else Long.MAX_VALUE
            if (minOf(tAt, fAt) > deadline || ran >= maxCallbacks) break
            if (tAt <= fAt) { timers.poll(); advanceTo(tAt); ran++; runTimer(t!!, maxRuns) }
            else { advanceTo(fAt); ran++; runFrame() }
        }
    }
    private fun advanceTo(at: Long) { if (at > vnow) { skippedMs += at - vnow; vnow = at } }

    // ------------------------------------------------------------------ real-time loop
    /** Script thread only: (re)schedule the pump for the next due timer, frame or redraw. Nothing pending means no wake-ups at all. */
    private fun rearm() {
        pump?.cancel(false); pump = null
        if (!live || stopped || !visible) return
        dropCancelled()
        var next = Long.MAX_VALUE
        timers.peek()?.let { next = it.at }
        if (frameAt >= 0 && frameAt < next) next = frameAt
        if (dirtyPending && lastInvalidate + MIN_REDRAW_MS < next) next = lastInvalidate + MIN_REDRAW_MS
        if (next == Long.MAX_VALUE) return
        val delay = maxOf(0L, next - realMs())
        try { pump = executor.schedule({ tick() }, delay, TimeUnit.MILLISECONDS) } catch (e: RejectedExecutionException) {}
    }

    /** Run everything that is due now, for at most about one frame's time, then tell the page if the DOM changed and sleep until the next one. */
    private fun tick() {
        pump = null
        if (stopped || !live || !visible) return
        val sliceEnd = System.nanoTime() + SLICE_NANOS
        while (!stopped && visible) {
            runSoon()
            dropCancelled()
            val now = realMs()
            val t = timers.peek()
            if (t != null && t.at <= now) { timers.poll(); runTimer(t, Int.MAX_VALUE) }
            else if (frameAt in 0..now) runFrame()
            else break
            noteChanges()
            if (System.nanoTime() > sliceEnd) break
        }
        runSoon()
        noteChanges()
        maybeInvalidate()
        rearm()
    }

    private fun noteChanges() { val v = page.doc.version; if (v != seenVersion) { seenVersion = v; dirtyPending = true; relayoutPending = true } }

    /** Redraws are requested at most once per frame, and only if a script changed the DOM (or scrolled a box) since the last one. */
    private fun maybeInvalidate() {
        if (!dirtyPending) return
        val now = realMs()
        if (now - lastInvalidate < MIN_REDRAW_MS) return
        dirtyPending = false; lastInvalidate = now
        page.scriptsChanged(relayoutPending); relayoutPending = false
    }

    companion object {
        /** A Kotlin exception from running script, for the log: the exception, its top Kotlin frames and, if known, the JS stack it came from. */
        fun describeFault(e: Throwable): String {
            val cause = (e as? EngineFault)?.cause ?: e
            val frames = cause.stackTrace.take(4).joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}(${it.fileName}:${it.lineNumber})" }
            val js = (e as? EngineFault)?.jsStack?.take(3)?.joinToString(" < ")
            return "$cause [$frames]" + if (js.isNullOrEmpty()) "" else " at $js"
        }
        /** In a live page, timers due within this much virtual time after `load` run before the first paint. */
        const val INITIAL_DRAIN_MS = 100L
        const val FRAME_MS = 16L
        const val MIN_REDRAW_MS = 16L
        const val SLICE_NANOS = 12_000_000L
        /** A click waits at most this long for the script thread to become free, then goes ahead without page scripts. */
        const val CLICK_QUEUE_MS = 300L
        /** Longest a click handler may run: the UI thread waits for it (Android reports an unresponsive app after 5 s). */
        const val CLICK_BUDGET_MS = 1000L
    }
}
