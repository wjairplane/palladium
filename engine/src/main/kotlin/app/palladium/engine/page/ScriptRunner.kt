package app.palladium.engine.page

import app.palladium.engine.dom.Element
import app.palladium.engine.dom.InsertionHook
import app.palladium.engine.dom.Node
import app.palladium.engine.dom.Text
import app.palladium.engine.js.*
import app.palladium.engine.js.dom.DomBindings
import app.palladium.engine.js.dom.FrameBridge
import app.palladium.engine.js.dom.StructuredClone
import app.palladium.engine.js.dom.EventObj
import app.palladium.engine.js.dom.FontApis
import app.palladium.engine.js.dom.MediaApis
import app.palladium.engine.js.dom.NetApis
import app.palladium.engine.js.dom.WebApis
import app.palladium.engine.layout.UrlUtil
import app.palladium.engine.net.Charsets
import app.palladium.engine.net.Request
import app.palladium.engine.net.RequestPolicy
import java.util.PriorityQueue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Future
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
 * on the same thread under the same rules ([runEvent]).
 *
 * Scripts that scripts insert (`createElement('script')` + `appendChild`) are prepared at insertion ([hook]): inline ones run at
 * once, external ones are fetched on the page's pool and run as their own task when fetched (async ones as they arrive,
 * `async = false` ones in insertion order), then get `load`/`error`. During the load both modes wait for them before `load`
 * (a live page only for [LIVE_LOAD_WAIT_MS]); a deterministic page runs them in insertion order, waiting for each, so the
 * result never depends on network timing.
 *
 * Module scripts (`type=module`, inline or external) run with their whole static import graph: the graph is fetched in parallel on the
 * page's pool (each module compiled there, its imports requested as soon as it arrives), then built into the realm's module map on the
 * script thread, linked and evaluated ([ModuleSystem]). They are deferred (inline ones too, unless `async`), so they run after the classic
 * scripts, in document order with the `defer` ones, before DOMContentLoaded; a script-inserted one is async like any inserted script.
 * `import()` fetches its graph the same way but never blocks the script thread (a deterministic page waits for it before moving virtual
 * time on). `nomodule` scripts never run. Import maps (`<script type=importmap>`) are read before any module is loaded.
 */
class ScriptRunner(private val page: Page, shared: ScheduledThreadPoolExecutor? = null) {
    private class Timer(val id: Int, val at: Long, val seq: Long, val fn: Any?, val args: Array<Any?>, val interval: Long?, val nesting: Int) { var runs = 0 }
    private class Frame(val id: Int, val fn: Any?)
    /** A script-inserted external script: fetched on the page's pool, run on the script thread. */
    private class Dyn(val el: Element, val url: String, val inOrder: Boolean, val module: Boolean = false) { @Volatile var result: Fetched? = null; var future: Future<Fetched>? = null }
    private class Fetched(val code: String?, val error: String?)
    private enum class Kind { NONE, CLASSIC, MODULE }
    /** [Fetched.error] of a download cut short by closing the page: not a failure to report. */
    private val CANCELLED = "cancelled"

    /** A frame of another origin may go on past its budget too (a human-verification widget computes for seconds on a phone), but for no longer than this. */
    private val SCRIPT_BUDGET_MS get() = page.scriptBudgetMs
    private val CALLBACK_BUDGET_MS get() = maxOf(page.scriptBudgetMs / 2, 1L)
    /** The WHATWG "JavaScript MIME types": the only ones a module script may be served as. */
    private val jsMimes = setOf("application/ecmascript", "application/javascript", "application/x-ecmascript", "application/x-javascript", "text/ecmascript", "text/javascript", "text/javascript1.0", "text/javascript1.1", "text/javascript1.2", "text/javascript1.3", "text/javascript1.4", "text/javascript1.5", "text/jscript", "text/livescript", "text/x-ecmascript", "text/x-javascript")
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
    /** How long creating the page's realm took: a measure of the device's speed (see [speed]). */
    @Volatile private var setupMs = 0L
    private var loadDeadline = 0L  // nanoTime by which the page's initial scripts must all be done; 0 = none

    // Script-inserted scripts (script thread only, except [inflight]).
    private val dynQueue = ArrayList<Dyn>()          // fetching or fetched, not yet run; insertion order
    private val inflight = ConcurrentLinkedQueue<Future<*>>()
    private var pumping = false
    private val arrivals = java.util.concurrent.LinkedBlockingQueue<Dyn>()   // fetches done: wakes a live page waiting during its load
    private var dynHeld = false                       // fetched while the page was hidden: run when it shows
    private var dynBytes = 0L
    private var capLogged = false
    /** Parser scripts still to run during the load (document.write adds to it). */
    private var parserQueue: ArrayList<Element>? = null
    private var parserIndex = 0

    // Counters for the "scripts:" summary line and the error cap.
    private var nFound = 0; private var nRun = 0; private var nFetchFailed = 0; private var nSkippedType = 0
    private var nModulesRun = 0; private var nModulesFailed = 0; private var nSkippedNoModule = 0
    private var nDynamic = 0; private var nDynamicRun = 0; private var nErrors = 0; private var nNotShown = 0; private var nBudget = 0
    private var deadlineHit = false
    /** A live page's load stopped waiting for its scripts, which went on. */
    @Volatile private var loadOutlasted = false

    @Volatile private var live = false
    @Volatile private var visible = true
    @Volatile private var stopped = false
    @Volatile private var hasPending = false
    @Volatile private var realm: Realm? = null
    private var host: DomBindings.Host? = null
    /** The dedicated workers this window's scripts made (see Workers.kt). */
    internal val workers = WorkerSet(this, page)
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
        if (Thread.currentThread() === scriptThread && inGuarded > 0) { soon.add(task); return }   // within a task: runs right after it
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

    /** A frame runs its scripts on the thread of the page that holds it (one script thread for the whole frame tree: windows of one page call each other's functions directly). */
    private val ownsExecutor = shared == null
    private val executor: ScheduledThreadPoolExecutor = shared ?: ScheduledThreadPoolExecutor(1) { r -> Memory.guard(Thread(null, r, "palladium-js", 64L * 1024 * 1024)).also { it.isDaemon = true; Profiler.watch(it) } }.also {
        it.removeOnCancelPolicy = true; it.setKeepAliveTime(30, TimeUnit.SECONDS); it.allowCoreThreadTimeOut(true)
    }
    /** The thread pool the frames of this page run their scripts on. */
    val sharedExecutor: ScheduledThreadPoolExecutor get() = executor
    private fun stopExecutor() { if (ownsExecutor) executor.shutdown() }

    private fun realNanos() = System.nanoTime() - epoch + skippedMs * 1_000_000
    private fun realMs() = realNanos() / 1_000_000
    private fun time() = if (live) realMs() else vnow

    /** Run the page's scripts, fire DOMContentLoaded/load, then run the first timers. All of it stops after [timeoutMs]. */
    fun run(timeoutMs: Long = 15000) {
        val t0 = System.nanoTime()
        val root = page.doc.documentElement
        val all = if (root == null) emptyList() else (sequenceOf(root) + root.descendants()).filter { it.isHtml("script") }.toList()
        // parser scripts never run again (moved, cloned, re-inserted), whether or not they run now
        for (e in all) { e.scriptStarted = true; e.parserInserted = true; e.forceAsync = false }
        val scripts = all.filter { kindOf(it) != Kind.NONE }
        nFound = all.size; nSkippedType = all.size - scripts.size
        if (scripts.isEmpty()) {
            // a page with iframes (and a frame, which a script of the page may ask for) keeps its runner: windows are made on demand
            if (page.parentPage == null && !page.hasFrameElements()) { stopped = true; stopExecutor() }
            page.platform.log("scripts: ${summary(t0)}"); return
        }
        // classic scripts in document order (async ones included: deterministic), then `defer` ones, as after parsing in a browser
        // (a module is deferred whatever its attributes, unless async; `defer` means nothing on one)
        val (deferred, normal) = scripts.partition { if (kindOf(it) == Kind.MODULE) !it.hasAttribute("async") else it.hasAttribute("defer") && !it.hasAttribute("async") && !it.getAttribute("src").isNullOrBlank() }
        var end = t0 + timeoutMs * 1_000_000
        // a frame's scripts wait for the page's own task on the shared thread: its clock starts when it gets to run, not when it was queued
        if (page.parentPage == null) loadDeadline = end
        // a live page is already on screen: past the deadline its scripts go on as the page's own work (each task still under its
        // budget), only the load stops waiting for them; a bare page (tests, the desktop tool) stops them, deterministically
        val live = page.liveScripts
        submit(timeoutMs + 1000 + (if (page.parentPage != null) FRAME_QUEUE_MS else 0L), stopOnTimeout = !live) {
            if (page.parentPage != null) { end = System.nanoTime() + timeoutMs * 1_000_000; loadDeadline = end }
            try { runAll(normal + deferred) } finally { loadDeadline = 0 }
        }
        // what loading queued (first observer reports, which often start lazy loading) also runs before the first paint
        if (!stopped && !loadOutlasted) submit(maxOf(0L, (end - System.nanoTime()) / 1_000_000) + 1000, stopOnTimeout = !live) {}
        val tm = page.timing
        tm.scriptsMs = (System.nanoTime() - t0) / 1_000_000; tm.forcedLayouts = layoutBridge.layouts; tm.forcedLayoutMs = layoutBridge.layoutNanos / 1_000_000
        tm.scriptFetchWaitMs = fetchWaitNanos / 1_000_000
        page.platform.log("scripts: ${summary(t0)}")
    }

    /** "12 found, 9 run, 2 failed to fetch, 1 skipped (type), 3 errors, 4 timers pending, live, 820 ms" and what cut the load short. */
    private fun summary(t0: Long): String {
        val parts = ArrayList<String>()
        parts.add("$nFound found"); parts.add("$nRun run" + if (nModulesRun > 0) " ($nModulesRun modules)" else "")
        if (nDynamic > 0) parts.add("$nDynamic inserted by scripts ($nDynamicRun run${if (dynQueue.isNotEmpty()) ", ${dynQueue.size} still loading" else ""})")
        if (nFetchFailed > 0) parts.add("$nFetchFailed failed to fetch")
        if (nSkippedType > 0) parts.add("$nSkippedType skipped (type)")
        if (nSkippedNoModule > 0) parts.add("$nSkippedNoModule skipped (nomodule)")
        parts.add("$nErrors error${if (nErrors == 1) "" else "s"}" + if (nNotShown > 0) " ($nNotShown not shown)" else "")
        if (nModulesFailed > 0) parts.add("$nModulesFailed modules failed")
        realm?.let { if (it.moduleMap.isNotEmpty()) parts.add("${it.moduleMap.size} module files") }
        workers.summary()?.let { parts.add(it) }
        if (nBudget > 0) parts.add("$nBudget stopped by the time budget")
        if (deadlineHit) parts.add(if (loadOutlasted) "load deadline passed, scripts go on" else "load deadline hit")
        if (realm != null && !stopped) { parts.add("${pending.size} timers pending"); parts.add(if (page.liveScripts) "live" else "deterministic") }
        else if (stopped && realm != null) parts.add("stopped")
        parts.add("${(System.nanoTime() - t0) / 1_000_000} ms" + if (setupMs > 0) " (realm setup $setupMs ms)" else "")
        return parts.joinToString(", ")
    }

    /**
     * Run [task] on the script thread and wait; a cancelled load stops the page's scripts, and so does a script still running after
     * [timeoutMs] if [stopOnTimeout] (else the wait ends and the task goes on: [loadOutlasted]).
     */
    /** Harness only: runs [code] as a classic script appended to the body, on the script thread (a script element inserted from another thread is ignored). */
    fun evalHarness(code: String) { submit(30_000) { val d = page.doc; val e = d.createElement("script"); e.appendChild(d.createTextNode(code)); d.body?.appendChild(e) } }
    private fun <T> submit(timeoutMs: Long, stopOnTimeout: Boolean = true, task: () -> T): T? {
        val f = try { executor.submit<T> { try { task() } catch (e: Throwable) { if (e is OutOfMemoryError) outOfMemory("a script task") else if (!stopped) page.platform.log("js: $e"); throw e } } }
            catch (e: Throwable) { if (!stopped) page.platform.log("js: could not start script thread: $e"); return null }
        return try { f.get(timeoutMs, TimeUnit.MILLISECONDS) }
        catch (e: TimeoutException) {
            deadlineHit = true
            if (stopOnTimeout) { page.platform.log("js: still running after ${timeoutMs}ms, stopping it"); abort("the load took too long") }
            else { loadOutlasted = true; page.platform.log("js: still running after ${timeoutMs}ms: the load ends, the page's scripts go on") }
            null
        }
        catch (e: InterruptedException) { abort("load cancelled"); Thread.currentThread().interrupt(); null }   // navigation
        catch (e: Exception) { null }
    }

    /** Last resort for a script stuck somewhere that doesn't check the budget: kill the page's scripts and wait briefly. */
    private fun abort(reason: String) { shutdown(reason); if (ownsExecutor) try { executor.awaitTermination(1, TimeUnit.SECONDS) } catch (e: InterruptedException) {} }

    /** Stops the page's scripts for good: timers, animation frames, script fetches and whatever is running now. Safe from any thread. */
    fun shutdown(reason: String = "page closed") {
        val was = stopped
        stopped = true; live = false
        realm?.interrupted = true
        workers.terminateAll(reason)
        while (true) (inflight.poll() ?: break).cancel(true)   // abandoned: a fetch that still finishes posts nothing
        for (f in modFetches.values) f.completeExceptionally(java.util.concurrent.CancellationException())
        modFetches.clear(); importReady.clear()
        if (ownsExecutor) executor.shutdownNow() else pump?.cancel(false)
        if (!was && realm != null) page.platform.log("scripts: stopped ($reason)" + if (nNotShown > 0) ", $nNotShown more errors not shown" else "")
    }

    /**
     * [shutdown], and the runner lets go of its realm: the task running now (if any) finishes with its own reference and the heap
     * of a page that is being left is free as soon as that returns. Safe from any thread.
     */
    fun release(reason: String = "page closed") {
        shutdown(reason)
        realm = null; host = null
    }

    /** Waits up to [ms] for the script thread to end after [release] (a running task is interrupted and finishes on its own). */
    fun awaitEnd(ms: Long) { if (ownsExecutor) try { executor.awaitTermination(ms, TimeUnit.MILLISECONDS) } catch (e: InterruptedException) { Thread.currentThread().interrupt() } }

    /** Switch to real-time timers (see class comment). Called by the tab once the page is on screen. */
    fun startLive() {
        if (realm == null) return
        try { executor.execute {
            if (stopped) return@execute
            live = true
            if (vnow > realMs()) skippedMs += vnow - realMs()   // never let the clock run behind timers already due
            page.platform.log("scripts: timers live (${pending.size} pending${if (dynQueue.isNotEmpty()) ", ${dynQueue.size} scripts still loading" else ""})")
            rearm()
        } } catch (e: RejectedExecutionException) {}
    }

    /** Timers, animation frames and page events wait while the page isn't visible (background tab, app in the background). */
    fun setVisible(v: Boolean) {
        val changed = visible != v
        visible = v
        try { executor.execute {
            if (changed && live && !stopped) page.platform.log(if (v) "scripts: timers resumed (page visible)" else "scripts: timers paused (page hidden, ${pending.size} pending)")
            if (visible && held.isNotEmpty()) { val tasks = ArrayList(held); held.clear(); for (t in tasks) runTask(t) }
            if (visible) workers.resume()
            if (visible && dynHeld) { dynHeld = false; pumpDynamic(false); pumpImports(false); afterTask() }
            rearm()
        } } catch (e: RejectedExecutionException) {}
    }

    /**
     * Dispatch a click at [node] (or its nearest element) and wait for the answer: true if a listener called preventDefault.
     * For a deterministic page (tests, the desktop tool), which waits up to 5 s for the script thread and 10 s for the handler,
     * including the timers the click starts. A live page's host (the UI thread) must use [dispatchClickAsync] instead.
     */
    fun dispatchClick(node: Node?): Boolean {
        val q = java.util.concurrent.ArrayBlockingQueue<Boolean>(1)
        dispatchClickAsync(node) { q.offer(it) }
        return try { q.poll(16, TimeUnit.SECONDS) ?: true } catch (e: InterruptedException) { Thread.currentThread().interrupt(); false }
    }

    /**
     * Dispatch a click at [node] without waiting: [done] gets true if a listener called preventDefault, exactly once, on the script
     * thread or a timeout thread. The handlers run only if they can start within [CLICK_QUEUE_MS] (the script thread free and the
     * page not held by a layout); otherwise the click goes ahead without them ([done] (false)) and they never see it. Once started
     * they are waited for: they run under [CLICK_BUDGET_MS] and the answer comes as soon as they and their microtasks end, before
     * the observer checks and timers that follow. Only preventDefault skips the default action: a handler that throws or is
     * stopped by its budget doesn't, and if an engine stall keeps the answer back [CLICK_STALL_MS] the default action goes ahead and
     * the late answer is dropped. A deterministic page waits 5 s for the thread and runs the timers the click starts.
     * [note] gets a few words on what happened to the handlers (for the `tap:` log line), just before [done].
     */
    fun dispatchClickAsync(node: Node?, note: ((String) -> Unit)? = null, done: (Boolean) -> Unit) {
        var n = node; while (n != null && n !is Element) n = n.parent
        val target = n
        var clickEv: EventObj? = null
        dispatchAsync("click handler", target != null, note, { done(it || clickEv?.defaultPrevented == true) }) { h -> val e = h.hub.create("click", bubbles = true, cancelable = true, kind = "MouseEvent", composed = true); e.trusted = true; clickEv = e; h.hub.dispatch(h.wrap(target) as JSObject, e); e.defaultPrevented }
    }

    /**
     * The machinery of [dispatchClickAsync] for any input the host feeds the page (a key, typing, focus changes): [body] runs on the script thread under the
     * same budgets and returns true if the default action must be skipped (preventDefault). [hasTarget] false answers "none (no element)" at once.
     */
    fun dispatchAsync(label: String, hasTarget: Boolean, note: ((String) -> Unit)? = null, done: (Boolean) -> Unit, queueMs0: Long = CLICK_QUEUE_MS, body: (DomBindings.Host) -> Boolean) {
        val r = realm; val h = host
        if (r == null || h == null || !hasTarget || stopped) { note?.invoke(if (!hasTarget) "none (no element)" else "none (scripts stopped)"); done(false); return }
        val claimed = AtomicBoolean(); val answered = AtomicBoolean()
        val t0 = System.nanoTime()
        var why = "none"
        fun answer(prevented: Boolean) { if (answered.compareAndSet(false, true)) { note?.invoke(why); done(prevented) } }
        val live = page.liveScripts
        val budget = if (live) minOf(CALLBACK_BUDGET_MS, Page.scaledMs(CLICK_BUDGET_MS)) else CALLBACK_BUDGET_MS
        try { executor.execute {
            var ran = false
            try {
                var prevented0 = false
                guarded(budget, label) {
                    // claimed holding the page: a click that timed out waiting for the thread or for a layout never reaches the page
                    if (!claimed.compareAndSet(false, true)) return@guarded
                    ran = true
                    if (live) timeouts.schedule({ if (!answered.get()) { page.platform.log("js: ${if (label == "click handler") "click handler" else label} stalled, default action taken without its answer"); why = "stalled over $CLICK_STALL_MS ms, no answer"; answer(false) } }, Page.scaledMs(CLICK_STALL_MS), TimeUnit.MILLISECONDS)
                    prevented0 = body(h)
                    r.runMicrotasks()
                }
                if (!ran) return@execute
                // also when a handler threw or ran out of budget: only preventDefault cancels the default action. A live page answers
                // before what follows the task; a deterministic one after the timers the click started, so its callers see their effects
                val prevented = prevented0
                why = "ran ${(System.nanoTime() - t0) / 1_000_000} ms, " + (if (prevented) "preventDefault" else "not prevented")
                if (live) answer(prevented)
                else horizon = vnow + page.virtualTimerMs   // a click gives a deterministic page another stretch of virtual time
                afterTask()
                answer(prevented)
            } finally { if (ran) { if (!answered.get()) why = "ended abnormally after ${(System.nanoTime() - t0) / 1_000_000} ms"; answer(false) } }
        } } catch (e: RejectedExecutionException) { why = "skipped (scripts stopped)"; answer(false); return }
        val queueMs = if (live) queueMs0 else 5000L
        try { timeouts.schedule({ if (claimed.compareAndSet(false, true)) { page.platform.log(if (label == "click handler") "js: page scripts busy, click handled without them" else "js: page scripts busy, $label skipped"); why = "skipped (script thread busy ${queueMs} ms)"; answer(false) } }, queueMs, TimeUnit.MILLISECONDS) }
        catch (e: RejectedExecutionException) {}
    }

    /** Nesting of [guarded] on the script thread: an event posted from inside a task joins [soon]; posted between tasks it is queued. */
    private var inGuarded = 0
    private var foreignQueued = false

    /** What the script thread is running now (a script's URL, "timer", "click handler"...): named in error lines. */
    private var task = ""

    /**
     * Run [body] on the script thread inside the page's monitor with a time budget; however it ends, the thread stays usable.
     * Any other exception (a Kotlin one: an engine bug) ends only this script or callback and is logged with where it happened.
     */
    private fun guarded(ms: Long, what: String, body: () -> Unit) {
        val r = realm ?: return
        if (stopped) return
        synchronized(page.monitor) {
            scriptThread = Thread.currentThread(); inGuarded++
            val prev = Realm.enter(r)
            val prevTask = task; task = what
            // a bare page's scripts all end by the load deadline; a live page's tasks only by their own budgets
            val clip = if (page.liveScripts) 0L else loadDeadline
            val remaining = if (clip != 0L) maxOf((clip - System.nanoTime()) / 1_000_000, 1L) else Long.MAX_VALUE
            r.setBudget(minOf(ms, remaining)); r.hardDeadlineNanos = clip
            val t0 = System.nanoTime(); val l0 = layoutBridge.layouts; val ln0 = layoutBridge.layoutNanos
            val sibling = page.frames.takeIf { it.size > 0 || page.parentPage != null }?.let { siblingBudgets(r, minOf(ms, remaining)) }
            val prevExtender = r.extender
            r.extender = if (page.liveScripts && Page.extendLongTasks && what != "click handler") extender(t0) else null
            try { body(); if (!stopped) r.promiseOps.checkUnhandled() }
            catch (e: JSException) { r.reportError(e.value) }
            // how long, and how much of it was layouts the script forced: tells a slow loop from one that asks for layout again and again
            catch (e: ScriptTerminated) { if (!stopped) { if (System.getProperty("palladium.trace.terminated") != null) e.printStackTrace(); nBudget++; val n = layoutBridge.layouts - l0; page.platform.log("js: $what: ${e.message} [${(System.nanoTime() - t0) / 1_000_000} ms, $n forced layouts ${(layoutBridge.layoutNanos - ln0) / 1_000_000} ms]") } }
            catch (e: StackOverflowError) { page.platform.log("js: $what: stack overflow") }
            catch (e: OutOfMemoryError) { outOfMemory(what) }
            catch (e: Throwable) { engineFault(e) }   // an engine bug must not kill the timer loop or the page
            finally {
                r.clearBudget(); r.extender = prevExtender; Realm.leave(prev); task = prevTask; inGuarded--
                sibling?.invoke()
                if (inGuarded == 0) try { r.vm.scrubPools() } catch (e: Throwable) {}   // stale references in pooled frames would keep detached trees alive
                val ms = (System.nanoTime() - t0) / 1_000_000   // a callback that got through but took a large part of its budget (React's synchronous renders), so a near miss shows in the log too
                if (ms >= SLOW_CALLBACK_MS && !what.contains('/') && ++nSlowCallbacks <= MAX_SLOW_LINES && !stopped) page.platform.log("js: slow $what: $ms ms (${layoutBridge.layouts - l0} forced layouts)")
            }
        }
    }

    /**
     * What happens when a callback's budget runs out on a live page: it goes on, 50 ms at a time, until [Page.longTaskCapMs] of time
     * the page was visible. The budget is for runaways, and a slow phone takes seconds over work a desktop does in a few hundred ms:
     * React 18's default-priority renders (hydration included) are synchronous, one callback that cannot yield, and ending it mid-way
     * leaves a half-built page and React stuck for good (its render loop sets `executionContext` without a `finally`, so every later
     * render throws "Should not already be working"). Nothing but this callback waits (the UI thread never waits on scripts; a tap
     * skips the page's handlers while it runs). No sign tells a loop from such work, so the cap is all that is left of the protection.
     *
     * A page that is hidden meanwhile (the user switched apps, the screen went off) is not a runaway: the callback is parked
     * where it is until the page is shown again, and the hidden time does not count towards the cap. Ending it there left NYT's
     * skeleton on the screen for good (the tablet's log: "timer: script ran too long ... [2530 ms]" at the moment the page was hidden).
     */
    private fun extender(start: Long): (Realm) -> Boolean {
        var t0 = start
        return fun(rr: Realm): Boolean {
            if (stopped || rr.interrupted) return false
            if (!visible) {
                val w0 = System.nanoTime()
                page.platform.log("js: $task: paused while the page is hidden")
                while (!visible && !stopped && !rr.interrupted) {
                    try { Thread.sleep(100) } catch (e: InterruptedException) { return false }
                }
                if (stopped || rr.interrupted) return false
                t0 += System.nanoTime() - w0
            }
            val now = System.nanoTime()
            if (now - t0 > Page.scaledMs(if (page.thirdParty) minOf(Page.longTaskCapMs, Page.thirdPartyTaskCapMs) else Page.longTaskCapMs) * 1_000_000L) return false
            rr.deadlineNanos = now + 50_000_000L
            return true
        }
    }

    /** The realm of this runner's page, if it has one. */
    internal fun currentRealm(): Realm? = realm

    /**
     * A task of one window may call functions of another window of the same page (a parent calling into its frame). Those run in their own
     * realm, whose deadline is its own: so while this task runs, the realms of the whole frame tree that are not running a task of their own
     * get the same budget, and lose it with the task.
     */
    private fun siblingBudgets(self: Realm, ms: Long): (() -> Unit)? {
        val top = page.topPage
        var others: ArrayList<Realm>? = null
        fun consider(p: Page) { val rr = p.scriptRunner()?.currentRealm() ?: return; if (rr !== self && rr.deadlineNanos == 0L) { (others ?: ArrayList<Realm>().also { others = it }).add(rr) } }
        consider(top); for (c in top.frames.allContexts()) c.page?.let { consider(it) }
        val l = others ?: return null
        for (rr in l) rr.setBudget(ms)
        return { for (rr in l) rr.clearBudget() }
    }

    private fun engineFault(e: Throwable) { if (!stopped) logError("js: engine error in $task: ${describeFault(e)}") }

    private var nConsole = 0
    /** Page console output: long lines are cut and only the first [MAX_CONSOLE_LINES] per page are logged. */
    private fun console(s: String) {
        if (++nConsole > MAX_CONSOLE_LINES) { if (nConsole == MAX_CONSOLE_LINES + 1) page.platform.log("console: (more console output not shown)"); return }
        page.platform.log("console: " + if (s.length > 1500) s.take(1500) + "..." else s)
    }

    /** Error lines are capped per page so a failing loop cannot flood the log; the rest are counted (summary and stop lines). */
    private fun logError(line: String) { if (stopped) return; nErrors++;   // a page that was closed or stopped reports no more (its cancelled fetch() and XHR reject with an interruption)
         if (nErrors <= MAX_ERROR_LINES) page.platform.log(line) else nNotShown++ }

    /** Out of memory: the page's scripts are dropped from the app's heap rather than risking the whole app. */
    internal fun workerOutOfMemory() = outOfMemory("a worker")
    private fun outOfMemory(what: String) {
        stopped = true; live = false
        realm?.interrupted = true
        workers.terminateAll("out of memory")
        timers.clear(); frames.clear(); pending.clear(); held.clear(); soon.clear(); hasPending = false
        dynQueue.clear(); while (true) (inflight.poll() ?: break).cancel(true)
        realm = null; host = null; page.onImageSettled = null; page.onSheetSettled = null
        pump?.cancel(false); stopExecutor()   // the idle thread ends; later tasks are refused
        page.platform.log("js: $what: out of memory, page scripts stopped")
        page.platform.log("scripts: stopped (out of memory)")
    }

    /** Classic JavaScript or a module (`type=module`); anything else (JSON, templates, other languages) isn't run. */
    private fun kindOf(e: Element): Kind {
        val type = (e.getAttribute("type") ?: "").substringBefore(';').trim().lowercase()
        if (type == "module") return Kind.MODULE
        val lang = (e.getAttribute("language") ?: "").lowercase()
        return if (type in jsTypes && (lang.isEmpty() || lang.startsWith("javascript"))) Kind.CLASSIC else Kind.NONE
    }
    private fun runnable(e: Element) = kindOf(e) != Kind.NONE
    private fun isModule(e: Element) = kindOf(e) == Kind.MODULE
    private fun skippedTotal() = nSkippedType + nSkippedNoModule

    /** Called on the script thread (between scripts) once the render-blocking parser scripts have run: the page can be shown. */
    @Volatile var onRenderBlockingDone: (() -> Unit)? = null
    private var renderBlockingDone = false
    /** A classic script in `<head>` that isn't async or deferred: browsers don't paint before it has run. */
    private fun renderBlocking(s: Element): Boolean {
        val external = !s.getAttribute("src").isNullOrBlank()
        if (isModule(s)) return false
        if (external && (s.hasAttribute("async") || s.hasAttribute("defer"))) return false
        var n = s.parent; val head = page.doc.head ?: return false
        while (n != null) { if (n === head) return true; n = n.parent }
        return false
    }

    /** External parser scripts, fetching on the page's pool ([prefetch]). */
    private val fetches = HashMap<Element, Future<Fetched>>()
    /** Start downloading the document's external scripts now (the page can do other work, such as showing itself, meanwhile). Loading thread. */
    fun prefetch() {
        val root = page.doc.documentElement ?: return
        val every = (sequenceOf(root) + root.descendants()).toList()
        readImportMap(every)
        val all = every.filter { it.isHtml("script") && runnable(it) }
        // `nomodule` scripts never run (this engine runs modules), so they aren't fetched
        for (s in all) if (s !in fetches && !(!isModule(s) && s.hasAttribute("nomodule"))) {
            val src = s.getAttribute("src")?.takeIf { it.isNotBlank() }
            if (src != null) {
                val url = UrlUtil.resolve(page.doc.url, src.trim())
                if (isModule(s)) requestModule(url, moduleMode(s) == true)
                else startFetch(url)?.let { fetches[s] = it }
            } else if (isModule(s)) prefetchInlineModule(s.textContent, moduleMode(s) == true)
        }
        for (l in every) if (l.isHtml("link") && (l.getAttribute("rel") ?: "").split(' ').any { it.equals("modulepreload", true) })
            l.getAttribute("href")?.takeIf { it.isNotBlank() }?.let { requestModule(UrlUtil.resolve(page.doc.url, it.trim()), l.getAttribute("crossorigin").equals("use-credentials", true)) }
    }

    /** Makes the page's script realm (once): its builtins, DOM, web APIs and window. Script thread. */
    private fun setupRealm(): Realm {
        realm?.let { return it }
        val setup0 = System.nanoTime()
        val r = Realm()
        r.errorReporter = { reportUncaught(it) }
        r.foreignWork = { if (!foreignQueued && !stopped && inGuarded == 0) { foreignQueued = true; runEvent { foreignQueued = false } } }
        r.internalErrorReporter = { engineFault(it) }
        r.onUnhandledRejection = { p, reason -> unhandledRejection(p, reason) }
        // `import()` needs the module graph loader, which doesn't exist yet: it rejects (one log line per page)
        r.currentTimeMillis = { Math.floor(wallStart + realNanos() / 1e6) }
        r.nowMillis = { realNanos() / 1e6 }   // performance.now, event and frame times: the timers' clock
        r.throttle = Page.scriptThrottle
        JsShell.installConsole(r) { console(it) }
        val h = DomBindings.install(r, page.doc, layoutBridge)
        realm = r; host = h
        r.hostPage = page; r.global.host = page
        scriptThread = Thread.currentThread()
        h.frames = frameBridge
        h.rewritable = page.parentPage != null
        r.modules.host = moduleHost
        h.log = { page.platform.log("js: $it") }
        h.submitForm = { f, s -> page.onSubmit?.invoke(f, s) }
        h.activate = { e -> page.onActivate?.invoke(e) }
        h.docUrl = { page.doc.url }
        WebApis.install(r, page.doc, h, page.http.storage, page.sessionStorage)
        FontApis.install(r, page.doc, h, page.fontSet) { page.syncFontRules() }
        if (page.liveScripts) NetApis.install(r, page.doc, h, page.http, page.referrer, { page.referrerPolicy }, background = { t -> try { inflight.removeIf { it.isDone }; inflight.add(page.submitFetch(t)); true } catch (e: RejectedExecutionException) { false } }, post = { runEvent(it) }, blobOwner = page)
        else NetApis.install(r, page.doc, h, page.http, page.referrer, { page.referrerPolicy }, blobOwner = page)
        WorkerApis.install(r, workers)
        installWindow(r)
        // audio and video, where the platform can play them (else the stub of net-prelude.js stays); after the window: it adds to navigator
        page.media()?.let { m -> m.eventPoster = { e, t -> postElementEvent(e, t) }; m.taskPoster = { runEvent(it) }; MediaApis.install(r, m) }
        setupMs = (System.nanoTime() - setup0) / 1_000_000
        page.onRealmCreated?.invoke(r)
        page.doc.insertionHook = hook
        h.images = pageImages
        page.onImageSettled = { u -> imageWatcher.settled(u) }
        page.onSheetSettled = { u -> sheetWatcher.settled(u) }
        imageWatcher.watchDocument()
        return r
    }

    /** The realm of this page's window, made now if the page has none yet (a script asks for the window of a frame that has no scripts of its own). Script thread. */
    fun ensureRealm(): Realm? {
        if (stopped) return null
        realm?.let { return it }
        val r = setupRealm()
        host?.readyState = "complete"   // made on demand, after the document was parsed: nothing is loading
        if (page.timersStarted) startLive()
        return r
    }
    /** The wrapper of this page's document in its own realm (what another window's `contentDocument` gives). */
    fun documentWrapper(): Any? { ensureRealm(); return host?.wrap(page.doc) }
    /** The wrapper of [n] (a node of this page's document) in this page's realm. */
    fun wrapNode(n: Node): Any? = host?.wrap(n)
    /** `load` and the like at an element of this page, as an event of its own after what runs now. */
    fun postElementEvent(e: Element, type: String) { runEvent { elementEvent(e, type) } }

    private val frameBridge = object : FrameBridge {
        override fun windowOf(e: Element): Any? { val c = page.frames.forElement(e) ?: return null; return if (c.blocked) null else c.windowObject() }
        override fun documentOf(e: Element, viewer: Realm): Any? {
            val c = page.frames.forElement(e) ?: return null
            if (c.blocked || !c.accessibleFrom(viewer)) return null
            return c.current()?.scriptRunnerOrInert()?.documentWrapper()
        }
    }

    /**
     * `window.postMessage` arriving at this window: [data] is cloned into this realm now (the sender may change it right after), and a `message`
     * event follows as a task of its own. Ports in [transfer] come along as ports of this realm tied to the sender's.
     */
    fun deliverMessage(from: Realm, data: Any?, sourceOrigin: String, sender: Page?, transfer: List<Any?>) {
        val r = ensureRealm() ?: return
        val cloned = StructuredClone(from, r).clone(data)
        val ports = ArrayList<Any?>()
        for (t in transfer) if (t is JSObject && JS.isCallable(t.get("_forward", t))) ports.add(transferPort(from, r, t))
        runEvent {
            val h = host ?: return@runEvent; val rr = realm ?: return@runEvent
            val ev = h.hub.create("message", bubbles = false, cancelable = false, kind = "MessageEvent"); ev.trusted = true   // a message posted by a window is dispatched by the browser: isTrusted (Turnstile ignores the others)
            ev.defineData("data", cloned, PWEC); ev.defineData("origin", sourceOrigin, PWEC); ev.defineData("lastEventId", "", PWEC)
            ev.defineData("source", sender?.windowFor(rr) ?: JSNull, PWEC); ev.defineData("ports", rr.newArray(ports), PWEC)
            rr.isolate { h.hub.dispatch(rr.global, ev) }
        }
    }
    private fun transferPort(from: Realm, to: Realm, port: JSObject): Any? = Ports.transfer(from, to, port)
    /** The realm if one was made (no creation): a closed frame's window keeps it for the built-ins other windows still call. */
    internal fun realmIfMade(): Realm? = realm
    /** The global object of the page's window (see [ensureRealm]). */
    fun globalObject(): JSObject? = ensureRealm()?.global

    private fun runAll(scripts: List<Element>) {
        // external parser scripts are fetched in parallel on the page's pool, then run in order
        prefetch()
        val r = setupRealm()
        val h = host!!
        val queue = ArrayList(scripts); parserQueue = queue
        h.onWrite = { written -> val ok = written.filter { runnable(it) }; queue.addAll(parserIndex + 1, ok.filter { !isModule(it) }); queue.addAll(ok.filter { isModule(it) }); nFound += written.size }   // written modules are deferred: after the rest
        var inline = 0
        parserIndex = 0
        while (parserIndex < queue.size) {
            val s = queue[parserIndex]
            if (stopped) return
            if (!renderBlockingDone && !renderBlocking(s)) { renderBlockingDone = true; onRenderBlockingDone?.invoke() }
            if (!page.liveScripts && loadDeadline != 0L && System.nanoTime() > loadDeadline) { deadlineHit = true; page.platform.log("js: page took too long to load, skipping the remaining scripts"); break }
            val src = s.getAttribute("src")?.takeIf { it.isNotBlank() }
            if (isModule(s)) { runStaticModule(s, src?.let { UrlUtil.resolve(page.doc.url, it.trim()) }); runSoon(); parserIndex++; continue }
            if (s.hasAttribute("nomodule")) { nSkippedNoModule++; parserIndex++; continue }
            if (src != null) {
                val url = UrlUtil.resolve(page.doc.url, src.trim())
                val res = awaitFetch(fetches[s] ?: startFetch(url), url, if (page.liveScripts) 0L else loadDeadline)
                if (res?.code != null) { runClassic(s, res.code, url); guarded(CALLBACK_BUDGET_MS, "script load event") { elementEvent(s, "load") } }
                else {
                    if (res != null && res.error != CANCELLED) { nFetchFailed++; page.platform.log("js: fetch failed $url: ${res.error}") }
                    guarded(CALLBACK_BUDGET_MS, "script error event") { elementEvent(s, "error") }
                }
            } else runClassic(s, s.textContent, "inline#${++inline}")
            runSoon()
            parserIndex++
        }
        parserQueue = null
        if (!renderBlockingDone) { renderBlockingDone = true; onRenderBlockingDone?.invoke() }
        fire(r, h, "DOMContentLoaded", target = h.wrap(page.doc) as JSObject, state = "interactive")
        // `load` waits for the scripts inserted so far (a live page only briefly: later ones run as they arrive)
        if (dynQueue.isNotEmpty()) pumpDynamic(true, if (page.liveScripts) minOf(loadDeadline, System.nanoTime() + Page.scaledMs(LIVE_LOAD_WAIT_MS) * 1_000_000) else loadDeadline)
        if (pendingImports.get() > 0) pumpImports(true, if (page.liveScripts) minOf(loadDeadline, System.nanoTime() + Page.scaledMs(LIVE_LOAD_WAIT_MS) * 1_000_000) else loadDeadline)
        fire(r, h, "load", target = r.global, state = "complete")
        if (page.liveScripts) drainVirtual(vnow + INITIAL_DRAIN_MS, 200, Int.MAX_VALUE)   // intervals carry on live afterwards
        else { horizon = vnow + page.virtualTimerMs; drainVirtual(horizon, virtualCallbacks(page.virtualTimerMs), 20) }
        runSoon()
        seenVersion = page.doc.renderVersion   // from here on, DOM changes ask for a redraw
    }

    /** Run one classic script as its own task: `document.currentScript` is [e] meanwhile. */
    private fun runClassic(e: Element, code: String, name: String) {
        val r = realm ?: return
        runScriptTask(e, name) { r.runScript(code, name) }
    }

    /** One script's own task (budget, slow-script line, progress): `document.currentScript` is [current] meanwhile (null for a module). */
    private fun runScriptTask(current: Element?, name: String, body: () -> Unit) {
        val h = host ?: return
        val prev = h.currentScript
        h.currentScript = current
        val t0 = System.nanoTime(); val l0 = layoutBridge.layouts; val ln0 = layoutBridge.layoutNanos
        try { guarded(SCRIPT_BUDGET_MS, name) { body() } } finally { h.currentScript = prev }
        nRun++
        val ms = (System.nanoTime() - t0) / 1_000_000
        if (ms >= SLOW_SCRIPT_MS && ++nSlow <= MAX_SLOW_LINES) {
            val n = layoutBridge.layouts - l0
            page.platform.log("js: slow script ${if (name.length > 100) name.take(70) + "..." + name.takeLast(20) else name}: $ms ms" + if (n > 0) " ($n forced layouts ${(layoutBridge.layoutNanos - ln0) / 1_000_000} ms)" else "")
        }
        if (loadDeadline != 0L) page.onScriptProgress?.invoke(nRun, maxOf(nRun, nFound - skippedTotal()))
    }
    private var importLogged = false
    private var nSlow = 0
    private var nSlowCallbacks = 0
    /** Time the script thread spent waiting for script downloads during the load. */
    private var fetchWaitNanos = 0L

    private fun fire(r: Realm, h: DomBindings.Host, type: String, target: JSObject, state: String) {
        h.readyState = state
        guarded(SCRIPT_BUDGET_MS, type) {
            try { h.hub.dispatch(target, h.hub.create(type, bubbles = type == "DOMContentLoaded", cancelable = false)) } catch (e: JSException) { r.reportError(e.value) }
            r.runMicrotasks()
        }
    }

    /** `load` or `error` at a script element (its onload/onerror property, attribute or listeners), then microtasks. Call inside a task. */
    private fun elementEvent(e: Element, type: String) {
        val h = host ?: return; val r = realm ?: return
        val target = h.wrap(e) as? JSObject ?: return
        r.isolate { h.hub.dispatch(target, h.hub.create(type, bubbles = false, cancelable = false)) }
        r.runMicrotasks()
    }

    // ------------------------------------------------------------------ fetching scripts
    private fun fetchScript(abs: String, module: Boolean?): Fetched = page.fetchingNow { fetchScriptNow(abs, module) }
    /**
     * A classic script is fetched as a no-cors request. A module script ([module] non-null: true for `crossorigin=use-credentials`) as in
     * a browser's CORS mode: cross-origin requests carry `Origin` and no cookies (unless use-credentials) and the response needs a matching
     * `Access-Control-Allow-Origin` (and `-Credentials: true` with credentials); the MIME type must be a JavaScript one, else the module
     * doesn't run. Not enforced: the CORS check of each redirect hop (only the final response is checked), UTF-8 decoding regardless of
     * the charset, `integrity`, `nonce`.
     */
    private fun fetchScriptNow(abs: String, module: Boolean?): Fetched = try {
        if (module == null) {
            val resp = page.http.fetch(Request(abs, headers = mapOf("Accept" to "*/*"), referrer = page.url, mode = "no-cors", destination = "script", referrerPolicy = page.referrerPolicy))
            val ct = resp.contentType.substringBefore(';').trim().lowercase()
            // browsers never run a script served as an image, audio, video or CSV (a tracking pixel loaded through a script tag is only an error event)
            if (resp.ok && (ct.startsWith("image/") || ct.startsWith("audio/") || ct.startsWith("video/") || ct == "text/csv")) Fetched(null, "blocked: a script can't be served as $ct")
            else if (resp.ok) Fetched(Charsets.decode(resp.body, resp.contentType.ifEmpty { "text/javascript" }), null) else Fetched(null, "HTTP ${resp.status}")
        } else {
            val docOrigin = originOf(page.doc.url)
            val cross = !abs.startsWith("data:", true) && originOf(abs) != docOrigin
            val creds = module || !cross
            val resp = page.http.fetch(Request(abs, headers = if (cross) mapOf("Accept" to "*/*", "Origin" to docOrigin) else mapOf("Accept" to "*/*"), referrer = page.url, credentials = creds, mode = "cors", destination = "script", referrerPolicy = page.referrerPolicy))
            val acao = resp.header("access-control-allow-origin")
            val ct = resp.contentType.substringBefore(';').trim().lowercase()
            when {
                !resp.ok -> Fetched(null, "HTTP ${resp.status}")
                cross && !((acao == "*" && !creds) || (acao == docOrigin && (!creds || resp.header("access-control-allow-credentials") == "true"))) ->
                    Fetched(null, "blocked by CORS policy: no matching Access-Control-Allow-Origin header for a module script (page origin $docOrigin)")
                ct !in jsMimes -> Fetched(null, "disallowed MIME type \"${resp.contentType}\": a module script must be served as JavaScript")
                else -> Fetched(Charsets.decode(resp.body, resp.contentType.ifEmpty { "text/javascript" }), null)
            }
        }
    } catch (e: Exception) { if (page.isCancel(e)) { page.noteCancelled("scripts"); Fetched(null, CANCELLED) } else Fetched(null, e.toString()) }

    /** Fetch [abs] on the page's pool; [then] runs on the pool thread when it is done (not after [shutdown]). Null if the page is shutting down. */
    private fun startFetch(abs: String, module: Boolean? = null, then: (Fetched) -> Unit = {}): Future<Fetched>? {
        if (stopped) return null
        return try { page.submitFetch { fetchScript(abs, module).also { if (!stopped) then(it) } }.also { inflight.add(it) } }
        catch (e: RejectedExecutionException) { null }
    }

    /** Wait (on the script thread) for a fetch until [deadline] (nanoTime, 0 = none); null if it timed out or the page stopped. */
    private fun awaitFetch(f: Future<Fetched>?, url: String, deadline: Long): Fetched? {
        if (f == null) return null
        if (!f.isDone) { val w0 = System.nanoTime(); try { f.get(if (deadline == 0L) 60_000L else maxOf(1L, (deadline - System.nanoTime()) / 1_000_000), TimeUnit.MILLISECONDS) } catch (e: Exception) {}; fetchWaitNanos += System.nanoTime() - w0 }
        return try { f.get(if (deadline == 0L) 60_000L else maxOf(1L, (deadline - System.nanoTime()) / 1_000_000), TimeUnit.MILLISECONDS) }
        catch (e: TimeoutException) { deadlineHit = true; page.platform.log("js: gave up waiting for $url (load deadline)"); null }
        catch (e: InterruptedException) { Thread.currentThread().interrupt(); null }
        catch (e: Exception) { null }
    }

    // ------------------------------------------------------------------ module scripts
    /** What fetching and compiling one module gave: its code, or why there is none ([error]: fetch; [parseError]; [retry]: compile again on the script thread, the pool thread's stack was too small). */
    private class ModSource(val fc: FunctionCode?, val error: String?, val parseError: SyntaxErrorEx?, val retry: Boolean, val code: String?)
    /** A module graph that can't be built: [kind] "fetch", "resolve" or "parse"; [value] the JS error to report, if any. */
    private class GraphError(val kind: String, val url: String, val value: Any?, val msg: String) : Exception(msg)

    /** Every module of the page by URL (failures too: as in a browser, a failed fetch is remembered). One download and one compile per URL. */
    private val modFetches = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<ModSource>>()
    @Volatile private var importMap = ImportMap.EMPTY
    private var importMapSeen = false
    /** `import()`s and script-inserted modules whose graph is still downloading, and the continuations of those that arrived. */
    private val pendingImports = java.util.concurrent.atomic.AtomicInteger()
    private val importReady = java.util.concurrent.LinkedBlockingQueue<() -> Unit>()
    private var pumpingImports = false
    private val moduleNames = HashMap<Element, String>()
    private val schemeRe = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")

    /** How an element's module fetch carries credentials: true for `crossorigin=use-credentials`, false otherwise (same-origin only); null for a classic script. */
    private fun moduleMode(e: Element): Boolean? = if (isModule(e)) e.getAttribute("crossorigin").equals("use-credentials", true) else null

    /** What a module is called in errors and logs: its URL, or `inline-module#N` for inline ones of the document. */
    private fun moduleName(s: Element, url: String?): String = url ?: moduleNames.getOrPut(s) { "inline-module#${moduleNames.size + 1}" }

    private val moduleHost = object : ModuleHost {
        override fun resolve(specifier: String, referrerUrl: String): String =
            try { importMap.resolve(specifier, referrerUrl) } catch (e: ResolveError) { throw (realm ?: Realm.current()).typeError(e.message ?: "cannot resolve module") }
        override fun baseUrl(fileName: String) = if (schemeRe.containsMatchIn(fileName)) fileName else page.doc.url
        override fun loadGraph(url: String, referrerUrl: String, done: (ModuleRecord?, Any?) -> Unit) {
            pendingImports.incrementAndGet()
            whenGraphReady(url, false) {
                importReady.offer {
                    pendingImports.decrementAndGet()
                    val r = realm
                    if (r != null) {
                        var rec: ModuleRecord? = null; var err: Any? = null
                        try { rec = buildGraph(url, false) }
                        catch (g: GraphError) { err = g.value ?: r.typeError("Failed to fetch dynamically imported module: $url" + if (g.msg != CANCELLED) " (${g.msg})" else "").value; noteFailure(g, "import()") }
                        guarded(SCRIPT_BUDGET_MS, "import()") { done(rec, err); r.runMicrotasks() }
                    }
                }
                postImports()
            }
        }
    }

    // ---- import maps
    private fun readImportMap(all: List<Element>) {
        if (importMapSeen) return
        for (e in all) if (e.isHtml("script") && (e.getAttribute("type") ?: "").trim().equals("importmap", true) && e.getAttribute("src").isNullOrBlank()) { importMapSeen = true; applyImportMap(e.textContent); return }
    }
    private fun applyImportMap(text: String) {
        try { importMap = ImportMap.parse(text, page.doc.url) } catch (e: IllegalArgumentException) { page.platform.log("js: import map ignored: ${e.message}") }
    }
    /** An import map inserted by script counts only if no module was requested yet and the document has none. */
    private fun lateImportMap(text: String) {
        if (importMapSeen || modFetches.isNotEmpty()) { page.platform.log("js: import map ignored (inserted after a module was requested, or the document already has one)"); return }
        importMapSeen = true; applyImportMap(text)
    }

    // ---- fetching the graph (pool threads)
    private fun compileSource(code: String, name: String): ModSource = try { ModSource(Modules.compile(code, name), null, null, false, null) }
        catch (e: SyntaxErrorEx) { ModSource(null, null, e, false, code) }
        catch (e: IllegalStateException) { ModSource(null, null, SyntaxErrorEx(e.message ?: "Syntax error", 0, 0), false, code) }
        catch (e: StackOverflowError) { ModSource(null, null, null, true, code) }

    /** Start (once) downloading and compiling the module at [url]; its imports are requested as soon as it is compiled. */
    private fun requestModule(url: String, creds: Boolean): java.util.concurrent.CompletableFuture<ModSource> {
        val f = java.util.concurrent.CompletableFuture<ModSource>()
        modFetches.putIfAbsent(url, f)?.let { return it }
        if (stopped) { f.cancel(true); return f }
        try {
            inflight.add(page.submitFetch {
                val res = fetchScript(url, creds)
                val ms = if (res.code == null) ModSource(null, res.error ?: "failed", null, false, null) else compileSource(res.code, url)
                if (!stopped) { f.complete(ms); prefetchImports(ms, url, creds) }
            })
        } catch (e: RejectedExecutionException) { f.cancel(true) }
        return f
    }
    private fun prefetchImports(ms: ModSource, url: String, creds: Boolean) {
        val reqs = ms.fc?.module?.requests ?: return
        for (spec in reqs) try { requestModule(importMap.resolve(spec, url), creds) } catch (e: ResolveError) {}
    }
    private fun prefetchInlineModule(text: String, creds: Boolean) {
        if (text.isBlank() || !text.contains("import") && !text.contains("export")) return
        try { inflight.add(page.submitFetch { prefetchImports(compileSource(text, "inline-module-prefetch"), page.doc.url, creds) }) } catch (e: RejectedExecutionException) {}
    }

    /** Calls [cb] on a pool thread once [url] and everything it imports (transitively) has been fetched, or failed. */
    private fun whenGraphReady(url: String, creds: Boolean, cb: () -> Unit) {
        val pending = java.util.concurrent.atomic.AtomicInteger(1)
        val seen = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        fun visit(u: String) {
            if (!seen.add(u)) return
            pending.incrementAndGet()
            requestModule(u, creds).whenComplete { ms, _ ->
                ms?.fc?.module?.requests?.forEach { spec -> try { visit(importMap.resolve(spec, u)) } catch (e: ResolveError) {} }
                if (pending.decrementAndGet() == 0) cb()
            }
        }
        visit(url)
        if (pending.decrementAndGet() == 0) cb()
    }

    // ---- building the graph (script thread)
    private fun awaitModule(f: java.util.concurrent.CompletableFuture<ModSource>, url: String): ModSource {
        val deadline = if (page.liveScripts) 0L else loadDeadline
        val w0 = System.nanoTime()
        try { return f.get(if (deadline == 0L) 60_000L else maxOf(1L, (deadline - System.nanoTime()) / 1_000_000), TimeUnit.MILLISECONDS) }
        catch (e: TimeoutException) { deadlineHit = true; page.platform.log("js: gave up waiting for $url (load deadline)"); throw GraphError("fetch", url, null, "timed out") }
        catch (e: InterruptedException) { Thread.currentThread().interrupt(); throw GraphError("fetch", url, null, CANCELLED) }
        catch (e: Exception) { throw GraphError("fetch", url, null, CANCELLED) }
        finally { fetchWaitNanos += System.nanoTime() - w0 }
    }

    /** The module record of [url] with its whole static graph built into the realm's module map (what is already there is reused); throws [GraphError]. */
    private fun buildGraph(url: String, creds: Boolean): ModuleRecord {
        val r = realm ?: throw GraphError("fetch", url, null, CANCELLED)
        val created = ArrayList<ModuleRecord>()
        val prev = Realm.enter(r)
        try { return buildModule(r, url, creds, created) }
        catch (e: Throwable) { for (m in created) r.modules.unregister(m); throw e }
        finally { Realm.leave(prev) }
    }
    private fun buildModule(r: Realm, url: String, creds: Boolean, created: ArrayList<ModuleRecord>): ModuleRecord {
        r.moduleMap[url]?.let { return it }
        val ms = awaitModule(requestModule(url, creds), url)
        if (ms.error != null) throw GraphError("fetch", url, null, ms.error)
        var fc = ms.fc
        if (fc == null) {
            val again = if (ms.retry) compileSource(ms.code!!, url) else ms
            fc = again.fc ?: throw GraphError("parse", url, again.parseError?.let { r.syntaxErrorAt(it, url).value } ?: r.syntaxError("stack overflow while parsing").value, again.parseError?.message ?: "stack overflow while parsing")
        }
        val rec = ModuleRecord(url, url, fc)
        r.modules.register(rec); created.add(rec)
        buildImports(r, rec, creds, created)
        return rec
    }
    private fun buildImports(r: Realm, rec: ModuleRecord, creds: Boolean, created: ArrayList<ModuleRecord>) {
        val reqs = rec.info.requests
        for (i in reqs.indices) {
            val u = try { importMap.resolve(reqs[i], rec.url) } catch (e: ResolveError) { throw GraphError("resolve", rec.url, r.typeError(e.message ?: "cannot resolve module").value, "${e.message} (imported by ${rec.url})") }
            rec.requested[i] = buildModule(r, u, creds, created)
        }
    }

    private fun noteFailure(g: GraphError, what: String) {
        nModulesFailed++
        if (g.msg == CANCELLED) return
        if (g.kind == "fetch") { nFetchFailed++; page.platform.log("js: fetch failed ${g.url}: ${g.msg}") }
        else page.platform.log("js: module failed (${g.kind}, $what): ${g.url}: ${g.msg}")
    }

    /**
     * Run a module script: build its graph, then link and evaluate it as a script task and fire `load` (also if it threw, as browsers do);
     * a graph that can't be built fires `error` (a syntax error in the script's own text is reported and `load` follows). A URL that was
     * already evaluated only fires `load`. [nested]: called inside a task that already has its budget (an inline module inserted by script).
     */
    private fun runModuleScript(e: Element, url: String?, name: String, text: String?, creds: Boolean, nested: Boolean = false, dynamic: Boolean = false) {
        val r = realm ?: return
        var rec: ModuleRecord? = null
        var rootParseError: Any? = null
        try {
            if (url != null) rec = buildGraph(url, creds)
            else {
                val prev = Realm.enter(r)
                val created = ArrayList<ModuleRecord>()
                try {
                    rec = try { r.parseModule(text ?: "", name, page.doc.url, inline = true) } catch (x: JSException) { rootParseError = x.value; null }
                    if (rec != null) { r.modules.register(rec); created.add(rec); try { buildImports(r, rec, creds, created) } catch (g: Throwable) { for (m in created) r.modules.unregister(m); throw g } }
                } finally { Realm.leave(prev) }
            }
        } catch (g: GraphError) {
            noteFailure(g, name)
            if (g.kind == "parse") guarded(CALLBACK_BUDGET_MS, "module error") { r.reportError(g.value); r.runMicrotasks() }
            guarded(CALLBACK_BUDGET_MS, "script error event") { elementEvent(e, if (g.kind == "parse" && g.url == url) "load" else "error") }
            return
        }
        if (rec == null) {
            nModulesFailed++
            guarded(CALLBACK_BUDGET_MS, "module error") { r.reportError(rootParseError); r.runMicrotasks() }
            guarded(CALLBACK_BUDGET_MS, "script load event") { elementEvent(e, "load") }
            return
        }
        val again = rec.evaluationRequested
        if (!again) {
            nModulesRun++; if (dynamic) nDynamicRun++
            if (nested) { val h = host; val prev = h?.currentScript; h?.currentScript = null; try { r.runModule(rec) } finally { h?.currentScript = prev }; nRun++ }
            else runScriptTask(null, name) { r.runModule(rec) }
        }
        guarded(CALLBACK_BUDGET_MS, "script load event") { elementEvent(e, "load") }
    }

    /** The document's own module script [s], at its turn after parsing ([url] null: inline). */
    private fun runStaticModule(s: Element, url: String?) {
        val name = moduleName(s, url)
        runModuleScript(s, url, name, if (url == null) s.textContent else null, moduleMode(s) == true)
    }

    private fun postImports() {
        if (stopped || !page.liveScripts) return
        try { executor.execute { if (stopped) return@execute; if (!visible) { dynHeld = true; return@execute }; pumpImports(false); afterTask() } } catch (e: RejectedExecutionException) {}
    }

    /** Run the continuations of `import()`s and inserted modules whose graph arrived; with [wait], until none is pending or [deadline] (nanoTime, 0 = 60 s). */
    private fun pumpImports(wait: Boolean, deadline: Long = 0L) {
        if (pumpingImports) return
        pumpingImports = true
        val end = if (deadline != 0L) deadline else System.nanoTime() + 60_000_000_000L
        try {
            while (!stopped) {
                var t = importReady.poll()
                if (t == null) {
                    if (!wait || pendingImports.get() <= 0) break
                    val left = (end - System.nanoTime()) / 1_000_000
                    if (left <= 0) break
                    val w0 = System.nanoTime()
                    t = try { importReady.poll(left, TimeUnit.MILLISECONDS) } catch (e: InterruptedException) { Thread.currentThread().interrupt(); null }
                    fetchWaitNanos += System.nanoTime() - w0
                    if (t == null) break
                }
                t(); runSoon()
            }
        } finally { pumpingImports = false }
    }

    // ------------------------------------------------------------------ images
    private val imageWatcher = ImageWatcher(page, { runEvent(it) }, { e, type -> elementEvent(e, type) })
    private val sheetWatcher = SheetWatcher(page, { runEvent(it) }, { e, type -> elementEvent(e, type) })
    /** What `<img>` properties read from the page: `complete`, `naturalWidth`, `currentSrc`. */
    private val pageImages = object : DomBindings.ImageApi {
        override fun currentSrc(e: Element) = page.imageChoice(e)?.url ?: ""
        override fun complete(e: Element) = page.imageChoice(e)?.let { page.imageState(it.url) != 0 } ?: true
        override fun natural(e: Element): Pair<Double, Double> {
            val c = page.imageChoice(e) ?: return 0.0 to 0.0
            val i = page.images[c.url] as? app.palladium.engine.layout.ImageInfo ?: return 0.0 to 0.0
            return i.width / c.density to i.height / c.density
        }
    }
    /** An `<img>` (or the `<picture>`/`<source>` around it) that scripts inserted or changed: the image it shows is fetched. */
    private fun imageChanged(n: Element, force: Boolean) {
        when {
            n.isHtml("img") -> imageWatcher.update(n, force)
            n.isHtml("source") -> (n.parent as? Element)?.takeIf { it.isHtml("picture") }?.let { pic -> for (i in pic.childElements) if (i.isHtml("img")) imageWatcher.update(i, false) }
            n.isHtml("picture") -> for (i in n.childElements) if (i.isHtml("img")) imageWatcher.update(i, false)
        }
    }

    // ------------------------------------------------------------------ script-inserted scripts
    /** DOM insertions and attribute changes by page scripts: a `<script>` that becomes connected (or gets its src or text) is prepared. */
    private val hook = object : InsertionHook {
        override fun inserted(nodes: List<Node>) {
            if (Thread.currentThread() !== scriptThread || stopped) return
            val found = ArrayList<Element>()
            for (n in nodes) {
                if (n is Text) (n.parent as? Element)?.takeIf { it.isHtml("script") }?.let { found.add(it) }
                if (n is Element) for (e in sequenceOf(n) + n.descendants()) if (e.isHtml("script")) found.add(e)
            }
            for (e in found) prepare(e)
            page.frames.elementsInserted(nodes)
            for (n in nodes) if (n is Element) { if (n.isHtml("img", "picture", "source")) imageChanged(n, false); for (d in n.descendants()) if (d.isHtml("img")) imageChanged(d, false) }
            for (n in nodes) if (n is Element) { if (n.isHtml("link")) sheetWatcher.update(n); for (d in n.descendants()) if (d.isHtml("link")) sheetWatcher.update(d) }
            for (n in nodes) if (n is Element) { if (n.isHtml("source") && (n.parent as? Element)?.isHtml("video", "audio") == true) page.media()?.sourceChanged(n, true) }
        }
        override fun attributeSet(e: Element, name: String) {
            if (Thread.currentThread() !== scriptThread || stopped) return
            if (e.isHtml("iframe")) page.frames.attributeChanged(e, name)
            if (name == "src" && e.isHtml("video", "audio")) page.media()?.sourceChanged(e, false)
            else if (name == "src" && e.isHtml("source") && (e.parent as? Element)?.isHtml("video", "audio") == true) page.media()?.sourceChanged(e, true)
            if (name == "src" && e.isHtml("script")) prepare(e)
            else if ((name == "href" || name == "rel") && e.isHtml("link")) sheetWatcher.update(e)
            else if (name == "src" || name == "srcset" || name == "sizes" || name == "media" || name == "type") { if (e.isHtml("img", "source")) imageChanged(e, e.isHtml("img") && (name == "src" || name == "srcset")) }
        }
    }

    /** HTML's "prepare the script element" for a script inserted by script: once per element ("already started"). */
    private fun prepare(e: Element) {
        if (e.scriptStarted || !e.isConnected) return
        val src = e.getAttribute("src")
        if (src == null && e.textContent.isEmpty()) return   // waits for its src or text
        val kind = kindOf(e)
        if (kind == Kind.NONE) {
            if (src == null && (e.getAttribute("type") ?: "").trim().equals("importmap", true)) { e.scriptStarted = true; lateImportMap(e.textContent) }
            return
        }
        e.scriptStarted = true
        if (kind == Kind.CLASSIC && e.hasAttribute("nomodule")) { nFound++; nSkippedNoModule++; return }
        nFound++; nDynamic++
        val h = host ?: return
        if (kind == Kind.MODULE) { prepareDynamicModule(e, src); return }
        if (src == null) {   // inline: runs now, inside the task that inserted it
            val r = realm ?: return
            val prev = h.currentScript; h.currentScript = e
            // nested in the inserting task: its microtasks run when that task ends
            try { r.isolate { r.evalScript(e.textContent, "inline#d$nDynamic") } } finally { h.currentScript = prev }
            nRun++; nDynamicRun++
            return
        }
        if (src.isBlank() || nDynamic > page.maxInsertedScripts || dynBytes > page.maxInsertedScriptBytes) {
            if (src.isNotBlank()) capReached()
            soon.add { elementEvent(e, "error") }   // as its own step, after the inserting code
            return
        }
        val url = UrlUtil.resolve(page.doc.url, src.trim())
        val d = Dyn(e, url, inOrder = !e.forceAsync && !e.hasAttribute("async"))
        dynQueue.add(d)
        d.future = startFetch(url) { res -> d.result = res; arrivals.offer(d); postPump() }
        if (d.future == null) dynQueue.remove(d)
    }

    /** Module scripts are async when inserted by script; an inline one runs as its own step after the inserting code. */
    private fun prepareDynamicModule(e: Element, src: String?) {
        if (src == null) {
            val name = "inline-module#d$nDynamic"
            soon.add { if (realm != null) runModuleScript(e, null, name, e.textContent, moduleMode(e) == true, nested = true, dynamic = true) }
            return
        }
        if (src.isBlank() || nDynamic > page.maxInsertedScripts) {
            if (src.isNotBlank()) capReached()
            soon.add { elementEvent(e, "error") }
            return
        }
        val url = UrlUtil.resolve(page.doc.url, src.trim())
        val creds = moduleMode(e) == true
        val d = Dyn(e, url, inOrder = !e.forceAsync && !e.hasAttribute("async"), module = true)
        val gf = java.util.concurrent.CompletableFuture<Fetched>()
        d.future = gf
        dynQueue.add(d)
        whenGraphReady(url, creds) { gf.complete(Fetched("", null)); d.result = Fetched("", null); arrivals.offer(d); postPump() }
    }

    private fun capReached() {
        if (capLogged) return
        capLogged = true
        page.platform.log("js: more than ${page.maxInsertedScripts} script-inserted scripts or ${page.maxInsertedScriptBytes / 1024} KB of them on this page, the rest are not run")
    }

    /** Pool thread: a fetch finished. A live page runs what is ready as a task of its own; a deterministic one runs them in [drainVirtual]. */
    private fun postPump() {
        if (stopped || !page.liveScripts) return
        try { executor.execute { if (stopped) return@execute; if (!visible) { dynHeld = true; return@execute }; pumpDynamic(false); afterTask() } } catch (e: RejectedExecutionException) {}
    }

    /**
     * Run fetched script-inserted scripts: those already fetched, async ones as they came and `async = false` ones in insertion
     * order. With [wait], until [deadline] or none is left: a live page (its load) waits for the next arrival; a deterministic
     * page runs every one in insertion order, waiting for each, so network timing never changes the result.
     */
    private fun pumpDynamic(wait: Boolean, deadline: Long = 0L) {
        if (pumping) return
        pumping = true
        try {
            while (!stopped) {
                var d: Dyn? = null
                var res: Fetched? = null
                if (wait && !page.liveScripts) {
                    d = dynQueue.firstOrNull() ?: break
                    res = d.result ?: awaitFetch(d.future, d.url, deadline) ?: break
                } else {
                    val firstInOrder = dynQueue.firstOrNull { it.inOrder }
                    d = dynQueue.firstOrNull { it.result != null && (!it.inOrder || it === firstInOrder) }
                    if (d != null) res = d.result
                    else if (!wait || dynQueue.isEmpty()) break
                    else {
                        val left = (deadline - System.nanoTime()) / 1_000_000
                        val w0 = System.nanoTime()
                        if (left <= 0 || (try { arrivals.poll(left, TimeUnit.MILLISECONDS) } catch (e: InterruptedException) { Thread.currentThread().interrupt(); null }).also { fetchWaitNanos += System.nanoTime() - w0 } == null) break
                        continue
                    }
                }
                dynQueue.remove(d!!)
                runDynamic(d, res!!)
                runSoon()
            }
        } finally { pumping = false }
    }

    private fun runDynamic(d: Dyn, res: Fetched) {
        if (d.module) { runModuleScript(d.el, d.url, d.url, null, moduleMode(d.el) == true, dynamic = true); return }
        val code = res.code
        if (code == null) { if (res.error != CANCELLED) { nFetchFailed++; page.platform.log("js: fetch failed ${d.url}: ${res.error}") } }
        else if (dynBytes + code.length > page.maxInsertedScriptBytes) capReached()
        else {
            dynBytes += code.length
            runClassic(d.el, code, d.url); nDynamicRun++
            guarded(CALLBACK_BUDGET_MS, "script load event") { elementEvent(d.el, "load") }
            return
        }
        guarded(CALLBACK_BUDGET_MS, "script error event") { elementEvent(d.el, "error") }
    }

    /** Deterministic page: scripts that timers or clicks inserted run before virtual time moves on (waiting for their fetch). */
    private fun drainDynamicDeterministic() {
        if (!page.liveScripts && pendingImports.get() > 0) pumpImports(true, if (loadDeadline != 0L) loadDeadline else System.nanoTime() + page.scriptTimeoutMs * 1_000_000)
        if (page.liveScripts || dynQueue.isEmpty()) return
        pumpDynamic(true, if (loadDeadline != 0L) loadDeadline else System.nanoTime() + page.scriptTimeoutMs * 1_000_000)
        if (dynQueue.isNotEmpty()) { page.platform.log("js: ${dynQueue.size} script-inserted scripts did not arrive in time, dropped"); dynQueue.forEach { it.future?.cancel(true) }; dynQueue.clear() }
    }

    // ------------------------------------------------------------------ errors
    /** An uncaught JS error: one log line with where it was thrown and a short stack, then the window's `error` event. */
    private fun reportUncaught(v: Any?) {
        val trace = (v as? JSError)?.trace ?: emptyList()
        val msg = JSException.describe(v)
        val top = trace.firstOrNull()
        logError("js error: $msg" + (if (top != null) " (${short(top)})" else " (in $task)") + trace.drop(1).take(4).joinToString("") { "\n    at ${if (it.fn.isEmpty()) short(it) else "${it.fn} (${short(it)})"}" })
        val r = realm ?: return; val h = host ?: return
        if (inErrorEvent) return   // an error in an error handler is only logged
        inErrorEvent = true
        try {
            val ev = h.hub.create("error", bubbles = false, cancelable = true, kind = "ErrorEvent")
            val file = top?.file ?: ""; val line = (top?.line ?: 0).toDouble(); val col = (top?.col ?: 0).toDouble()
            ev.defineData("message", "Uncaught $msg", PWEC); ev.defineData("filename", file, PWEC); ev.defineData("lineno", line, PWEC)
            ev.defineData("colno", col, PWEC); ev.defineData("error", v, PWEC)
            ev.handlerArgs = arrayOf("Uncaught $msg", file, line, col, v)   // window.onerror(message, source, lineno, colno, error)
            r.isolate { h.hub.dispatch(r.global, ev) }
        } finally { inErrorEvent = false }
    }
    private var inErrorEvent = false

    /** A promise rejected with no handler by the end of a task: logged, then `unhandledrejection` at the window. */
    private fun unhandledRejection(p: JSObject, reason: Any?) {
        val top = (reason as? JSError)?.trace?.firstOrNull()
        logError("js unhandled rejection: ${JSException.describe(reason)}" + if (top != null) " (${short(top)})" else " (in $task)")
        val r = realm ?: return; val h = host ?: return
        if (inErrorEvent) return
        inErrorEvent = true
        try {
            val ev = h.hub.create("unhandledrejection", bubbles = false, cancelable = true, kind = "PromiseRejectionEvent")
            ev.defineData("promise", p, PWEC); ev.defineData("reason", reason, PWEC)
            r.isolate { h.hub.dispatch(r.global, ev) }
            r.runMicrotasks()
        } finally { inErrorEvent = false }
    }

    private fun installWindow(r: Realm) = with(r) {
        /** setTimeout/setInterval: a timer nested more than 5 deep waits at least 4 ms, and intervals never go below 4 ms (as browsers do). */
        fun add(repeat: Boolean) = { _: Any?, a: Array<Any?>, _2: Any? ->
            val fn = a.arg(0)
            var delay = JS.toNumber(a.arg(1)).let { if (it.isNaN()) 0.0 else it }.coerceIn(0.0, 2147483647.0).toLong()
            val level = nesting + 1
            if (level > 5 && delay < 4) delay = 4
            if (Page.MSG_TRACE && delay >= 2000) page.platform.log("timer: ${if (repeat) "interval" else "timeout"} $delay ms set at ${r.vm.jsStack(6).joinToString(" < ") { l -> l.fn + " " + l.file.takeLast(24) + ":" + l.line + ":" + l.col }}")
            val id = nextId++
            pending.add(id); hasPending = true
            timers.add(Timer(id, time() + delay, seq++, fn, if (a.size > 2) a.copyOfRange(2, a.size) else emptyArray(), if (repeat) maxOf(delay, 4L) else null, level))
            // a cleared timer stays in the queue until its time (only the head is dropped): code that re-arms a long timeout on every event
            // (idle and debounce timers) would pile up closures, each with the scope it captured, for minutes
            if (timers.size > 512 && timers.size > 3 * pending.size) timers.removeIf { it.id !in pending }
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

        installLocationAndHistory(r)
        val nav = JSObject(objectProto)
        nav.defineData("userAgent", page.http.userAgent, PWEC)
        // the languages the Accept-Language header carries, so that scripts and servers see the same list
        val tags = page.http.acceptLanguage.split(',').map { it.substringBefore(';').trim() }.filter { it.isNotEmpty() }.ifEmpty { listOf("en-US", "en") }
        val uaString = page.http.userAgent
        nav.defineData("language", tags.first(), PWEC)
        nav.defineData("languages", newArray(tags), PWEC)
        nav.defineData("platform", if (uaString.contains("Android")) "Linux armv8l" else "Linux x86_64", PWEC)
        nav.defineData("cookieEnabled", true, PWEC)
        // what pages test for before using a feature
        nav.defineData("onLine", true, PWEC); nav.defineData("webdriver", false, PWEC); nav.defineData("hardwareConcurrency", Runtime.getRuntime().availableProcessors().coerceIn(1, 8).toDouble(), PWEC)
        // fingerprinting scripts walk these: empty lists (no plugins or MIME types to offer), like a phone's browser
        for (n in listOf("plugins", "mimeTypes")) {
            val list = newArray(emptyList())
            method(list, "item", 1) { _, _, _ -> JSNull }; method(list, "namedItem", 1) { _, _, _ -> JSNull }; if (n == "plugins") method(list, "refresh", 0) { _, _, _ -> Undefined }
            nav.defineData(n, list, PWEC)
        }
        method(nav, "javaEnabled", 0) { _, _, _ -> false }
        nav.defineData("pdfViewerEnabled", false, PWEC)
        nav.defineData("maxTouchPoints", 5.0, PWEC); nav.defineData("vendor", if (RequestPolicy.chromeMajor(uaString) != null) "Google Inc." else "", PWEC); nav.defineData("deviceMemory", 4.0, PWEC); nav.defineData("product", "Gecko", PWEC); nav.defineData("appName", "Netscape", PWEC)
        nav.defineData("appVersion", page.http.userAgent.removePrefix("Mozilla/"), PWEC); nav.defineData("doNotTrack", JSNull, PWEC)
        // navigator.sendBeacon: a POST that nobody waits for, through fetch (so CORS, cookies and the page's pool apply as for fetch); false if it can't be queued
        method(nav, "sendBeacon", 1) { _, a, _ ->
            val f = global.get("fetch", global)
            if (!JS.isCallable(f)) return@method false
            try {
                val init = JSObject(objectProto)
                init.defineData("method", "POST", PWEC); init.defineData("keepalive", true, PWEC); init.defineData("credentials", "include", PWEC)
                if (a.arg(1) !== Undefined && a.arg(1) !== JSNull) init.defineData("body", a.arg(1), PWEC)
                val p = call(f, Undefined, arrayOf(JS.toStringSafe(a.arg(0)), init))
                if (p is JSObject) { val c = p.get("catch", p); if (JS.isCallable(c)) call(c, p, arrayOf(native("beaconFailed", 1) { _, _, _ -> Undefined })) }
                true
            } catch (e: JSException) { false }
        }
        global.defineData("navigator", nav, PWC)
        isolate { evalScript("if (globalThis.__swInstall) { __swInstall(navigator); delete globalThis.__swInstall; }", "sw-install.js") }
        // navigator.userAgentData, for a User-Agent that claims Chromium: the same brands, mobile flag and platform as the Sec-CH-UA headers
        RequestPolicy.chromeMajor(uaString)?.let { major ->
            val mobile = RequestPolicy.isMobile(uaString); val platform = RequestPolicy.platformName(uaString)
            isolate { evalScript("""(function () {
                var brands = Object.freeze([['Chromium', '$major'], ['Not=A?Brand', '24'], ['Palladium', '0']].map(function (b) { return Object.freeze({ brand: b[0], version: b[1] }); }));
                var data = { brands: brands, mobile: $mobile, platform: '$platform' };
                function NavigatorUAData() {} var d = Object.create(NavigatorUAData.prototype);
                Object.defineProperty(NavigatorUAData.prototype, 'brands', { get: function () { return brands; }, enumerable: true, configurable: true });
                Object.defineProperty(NavigatorUAData.prototype, 'mobile', { get: function () { return $mobile; }, enumerable: true, configurable: true });
                Object.defineProperty(NavigatorUAData.prototype, 'platform', { get: function () { return '$platform'; }, enumerable: true, configurable: true });
                NavigatorUAData.prototype.toJSON = function () { return { brands: brands.slice(), mobile: $mobile, platform: '$platform' }; };
                NavigatorUAData.prototype.getHighEntropyValues = function (hints) {
                    var o = this.toJSON(); var all = { architecture: '', bitness: '', model: '', platformVersion: '${page.http.platformVersion}', uaFullVersion: '$major.0.0.0', wow64: false, formFactors: [$mobile ? 'Mobile' : 'Desktop'],
                        fullVersionList: [{ brand: 'Chromium', version: '$major.0.0.0' }, { brand: 'Not=A?Brand', version: '24.0.0.0' }, { brand: 'Palladium', version: '0.1' }] };
                    (hints || []).forEach(function (h) { if (h in all) o[h] = all[h]; });
                    return Promise.resolve(o);
                };
                Object.defineProperty(navigator, 'userAgentData', { get: function () { return d; }, enumerable: true, configurable: true });
            })();""", "ua-data.js") }
        }
        // window.postMessage: to this window or, through a frame's WindowProxy, to another one; the origin check, the clone and the `message` event are Page.postMessage's
        method(global, "postMessage", 1) { t, a, _ ->
            val opt = a.arg(1)
            val target: String; val transferV: Any?
            if (opt is JSObject) { target = opt.get("targetOrigin", opt).let { if (it === Undefined) "/" else JS.toStringSafe(it) }; transferV = opt.get("transfer", opt) }
            else { target = if (opt === Undefined) "/" else JS.toStringSafe(opt); transferV = a.arg(2) }
            val targetPage = ((t as? JSObject)?.host as? Page) ?: page
            targetPage.postMessage(Realm.current(), a.arg(0), target, if (transferV is JSArray) transferV.dense.toList() else emptyList())
            Undefined
        }
        method(global, "structuredClone", 1) { _, a, _ -> StructuredClone(this, this).clone(a.arg(0)) }
        installFrameWindow(r)
    }

    /** `parent`, `top`, `frames`, `length`, `frameElement`, `name` of a window that may have frames or be one. */
    private fun installFrameWindow(r: Realm) = with(r) {
        val g = global
        fun live(name: String, f: () -> Any?) = g.defineAccessor(name, native("get $name", 0) { _, _, _ -> f() }, native("set $name", 1) { _, a, _ -> g.defineData(name, a.arg(0), PWEC); Undefined }, PC or PE)
        val fc = page.frameContext
        if (fc != null) {
            live("parent") { fc.parentFor(r) ?: JSNull }
            live("top") { fc.topFor(r) ?: JSNull }
            // the element is a node of the parent's document: only for a parent that is the same origin
            live("frameElement") { if (fc.host.origin() != "null" && fc.host.origin() == page.origin()) fc.host.scriptRunner()?.wrapNode(fc.element) ?: JSNull else JSNull }
            g.defineData("name", fc.element.getAttribute("name") ?: "", PWEC)
            // inside a frame `window`, `self`, `frames` and `document.defaultView` are the frame's WindowProxy (the same object the parent gets from `iframe.contentWindow`)
            val me = fc.windowObject()
            host?.hub?.windowProxy = me
            g.defineData("window", me, PWC); g.defineData("self", me, PWC)
        }
        live("frames") { fc?.windowObject() ?: global }
        live("length") { page.frames.size.toDouble() }
        syncFrameIndices()
    }

    private var indexedFrames = 0
    private val namedFrames = HashSet<String>()
    /** `window[0]`, `window[1]`...: the child frames' windows, as accessor properties that follow the frame list. Under the frame tree's monitor (the realm belongs to the script thread). */
    internal fun syncFrameIndices() {
        synchronized(page.monitor) {
            val r = realm ?: return
            val n = page.frames.size
            for (i in indexedFrames until n) r.global.defineAccessor(i.toString(), r.native("get $i", 0) { _, _, _ -> page.frames[i]?.takeIf { !it.blocked }?.windowObject() ?: Undefined }, Undefined, PC)
            for (i in n until indexedFrames) r.global.delete(i.toString())
            indexedFrames = n
            // `window["frame-name"]`: named access to the child frames (an own property of the window wins, as on the web)
            for (nm in namedFrames.toList()) { val pr = r.global.getOwnProperty(nm); if (pr != null && pr.isAccessor && page.frames.let { fs -> (0 until fs.size).none { fs[it]?.element?.getAttribute("name") == nm } }) { r.global.delete(nm); namedFrames.remove(nm) } }
            for (i in 0 until n) {
                val nm = page.frames[i]?.element?.getAttribute("name")?.takeIf { it.isNotEmpty() && JS.arrayIndex(it) < 0 } ?: continue
                if (nm in namedFrames || r.global.hasOwn(nm)) continue
                namedFrames.add(nm)
                r.global.defineAccessor(nm, r.native("get $nm", 0) { _, _, _ -> (0 until page.frames.size).firstNotNullOfOrNull { j -> page.frames[j]?.takeIf { !it.blocked && it.element.getAttribute("name") == nm }?.windowObject() } ?: Undefined }, r.native("set $nm", 1) { _, a, _ -> r.global.defineData(nm, a.arg(0), PWEC); Undefined }, PC or PE)
            }
        }
    }

    // ------------------------------------------------------------------ location and history
    private var historyState: Any? = JSNull
    private var historyLength = 1
    private var scrollRestoration = "auto"
    private fun uri(u: String) = try { java.net.URI(u) } catch (e: Exception) { null }
    private fun originOf(u: String) = uri(u)?.let { if (it.host != null) "${it.scheme}://${it.rawAuthority}" else null } ?: "null"
    private fun noFragment(u: String) = u.substringBefore('#')

    /** `location` reads the page's current URL; assigning navigates the tab (a fragment-only change stays in the document). */
    private fun installLocationAndHistory(r: Realm) = with(r) {
        val loc = JSObject(objectProto)
        fun part(name: String, f: (java.net.URI?) -> String, set: ((String) -> String?)? = null) = loc.defineAccessor(name,
            native("get $name", 0) { _, _, _ -> f(uri(page.url)) },
            native("set $name", 1) { _, a, _ -> set?.invoke(JS.toStringSafe(a.arg(0)))?.let { navigate(it, false) }; Undefined }, PE or PC)
        part("href", { page.url }) { UrlUtil.resolve(page.doc.url, it.trim()) }
        part("protocol", { u -> (u?.scheme ?: "about") + ":" })
        part("host", { u -> u?.rawAuthority?.substringAfter('@') ?: "" })
        part("hostname", { u -> u?.host ?: "" })
        part("port", { u -> u?.port?.takeIf { it >= 0 }?.toString() ?: "" })
        part("pathname", { u -> u?.rawPath?.ifEmpty { "/" } ?: "" }) { p -> page.url.substringBefore('#').substringBefore('?').let { cur -> UrlUtil.resolve(cur, if (p.startsWith("/")) p else "/$p") } }
        part("search", { u -> u?.rawQuery?.takeIf { it.isNotEmpty() }?.let { "?$it" } ?: "" }) { q -> page.url.substringBefore('#').substringBefore('?') + (if (q.isEmpty() || q == "?") "" else "?" + q.removePrefix("?")) }
        part("hash", { u -> u?.rawFragment?.takeIf { it.isNotEmpty() }?.let { "#$it" } ?: "" }) { h -> noFragment(page.url) + "#" + h.removePrefix("#") }
        part("origin", { _ -> originOf(page.url) })
        method(loc, "assign", 1) { _, a, _ -> navigate(UrlUtil.resolve(page.doc.url, JS.toStringSafe(a.arg(0)).trim()), false); Undefined }
        method(loc, "replace", 1) { _, a, _ -> navigate(UrlUtil.resolve(page.doc.url, JS.toStringSafe(a.arg(0)).trim()), true); Undefined }
        method(loc, "reload", 0) { _, _, _ -> requestLoad(page.url, true); Undefined }
        method(loc, "toString", 0) { _, _, _ -> page.url }   // `new URL(x, location)`, "" + location
        method(loc, "valueOf", 0) { t, _, _ -> t }
        val doc = global.get("document", global) as? JSObject
        // `location = url` and `document.location = url` navigate too
        for (o in listOfNotNull(global, doc)) o.defineAccessor("location", native("get location", 0) { _, _, _ -> loc },
            native("set location", 1) { _, a, _ -> navigate(UrlUtil.resolve(page.doc.url, JS.toStringSafe(a.arg(0)).trim()), false); Undefined }, PE or PC)
        if (doc != null) for (n in listOf("URL", "documentURI")) getter(doc, n) { _, _, _ -> page.url }

        val hist = JSObject(objectProto)
        getter(hist, "length") { _, _, _ -> historyLength.toDouble() }
        getter(hist, "state") { _, _, _ -> historyState }
        accessor(hist, "scrollRestoration", { _, _, _ -> scrollRestoration }) { _, a, _ -> JS.toStringSafe(a.arg(0)).let { if (it == "auto" || it == "manual") scrollRestoration = it }; Undefined }
        fun change(a: Array<Any?>, replace: Boolean, what: String) {
            val json = if (a.arg(0) === Undefined) null else JsonBuiltins.stringify(this, a.arg(0), Undefined, Undefined) as? String
            if (a.arg(0) !== Undefined && json == null) throw makeException(errorProto, "DataCloneError: Failed to execute '$what' on 'History': the state could not be cloned.")
            val raw = a.arg(2)
            val target = if (JS.isNullish(raw)) page.url else UrlUtil.resolve(page.doc.url, JS.toStringSafe(raw).trim())
            if (originOf(target) != originOf(page.url) || !(target.startsWith("http:") || target.startsWith("https:") || target == page.url))
                throw makeException(errorProto, "SecurityError: Failed to execute '$what' on 'History': A history state object with URL '$target' cannot be created in a document with origin '${originOf(page.url)}' and URL '${page.url}'.")
            historyState = parseState(json)   // a copy, as with structured clone (here a JSON round trip)
            if (!replace) historyLength++
            page.changeUrl(target)
            page.onUrlChange?.invoke(target, replace, json, false)
        }
        method(hist, "pushState", 2) { _, a, _ -> change(a, false, "pushState"); Undefined }
        method(hist, "replaceState", 2) { _, a, _ -> change(a, true, "replaceState"); Undefined }
        method(hist, "back", 0) { _, _, _ -> page.onHistoryGo?.invoke(-1); Undefined }
        method(hist, "forward", 0) { _, _, _ -> page.onHistoryGo?.invoke(1); Undefined }
        method(hist, "go", 0) { _, a, _ -> val n = JS.toNumber(a.arg(0)).let { if (it.isNaN()) 0 else it.toInt() }; if (n == 0) requestLoad(page.url, true) else page.onHistoryGo?.invoke(n); Undefined }
        global.defineData("history", hist, PWC)
    }

    private fun parseState(json: String?): Any? = json?.let { j -> realm?.let { r -> try { JsonBuiltins.JsonParser(r, j).parseTop() } catch (e: JSException) { JSNull } } } ?: JSNull

    /** Script navigation to [abs]: a change of fragment only stays in this document (hashchange); anything else asks the tab to load it. */
    private fun navigate(abs: String, replace: Boolean) {
        if (abs.startsWith("javascript:", ignoreCase = true)) return
        if (abs.contains('#') && noFragment(abs) == noFragment(page.url)) {
            val old = page.url
            if (abs != old) {
                if (!replace) historyLength++
                historyState = JSNull
                page.changeUrl(abs)
                page.onUrlChange?.invoke(abs, replace, null, true)
                soon.add { hashChange(old, abs) }   // its own step, after the assigning script
            } else page.onUrlChange?.invoke(abs, true, null, true)   // same fragment: only scrolls
            return
        }
        requestLoad(abs, replace)
    }
    private fun requestLoad(abs: String, replace: Boolean) {
        val nav = page.onNavigate
        if (nav == null) { page.platform.log("js: navigation to $abs ignored (no tab)"); return }
        page.platform.log("scripts: page navigates to $abs${if (replace) " (replace)" else ""}")
        nav(abs, replace)
    }
    private fun hashChange(old: String, new: String) {
        val h = host ?: return; val r = realm ?: return
        val ev = h.hub.create("hashchange", bubbles = false, cancelable = false, kind = "HashChangeEvent")
        ev.defineData("oldURL", old, PWEC); ev.defineData("newURL", new, PWEC)
        r.isolate { h.hub.dispatch(r.global, ev) }
        r.runMicrotasks()
    }

    /** The tab moved to another entry of this document (back/forward over pushState or fragment entries): `popstate`, and `hashchange` if the fragment changed. */
    fun traversed(old: String, url: String, stateJson: String?) {
        runEvent {
            historyState = parseState(stateJson)
            val h = host ?: return@runEvent; val r = realm ?: return@runEvent
            val ev = h.hub.create("popstate", bubbles = false, cancelable = false, kind = "PopStateEvent")
            ev.defineData("state", historyState, PWEC)
            r.isolate { h.hub.dispatch(r.global, ev) }
            r.runMicrotasks()
            if (old.substringAfter('#', "") != url.substringAfter('#', "") && noFragment(old) == noFragment(url)) hashChange(old, url)
        }
    }

    /** The user followed a link to a fragment of this document: location follows and `hashchange` fires. */
    fun fragmentNavigated(old: String, url: String) {
        runEvent { historyLength++; historyState = JSNull; if (old != url) hashChange(old, url) }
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
            drainDynamicDeterministic()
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

    private fun noteChanges() { val v = page.doc.renderVersion; if (v != seenVersion) { seenVersion = v; dirtyPending = true; relayoutPending = true } }

    /** Redraws are requested at most once per frame, and only if a script changed the DOM (or scrolled a box) since the last one. */
    private fun maybeInvalidate() {
        if (!dirtyPending) return
        val now = realMs()
        if (now - lastInvalidate < MIN_REDRAW_MS) return
        dirtyPending = false; lastInvalidate = now
        page.scriptsChanged(relayoutPending); relayoutPending = false
    }

    companion object {
        /** file:line:col with a long URL (load.php?modules=...) cut in the middle, for log lines. */
        fun short(l: StackLine): String = (if (l.file.length > 100) l.file.take(70) + "..." + l.file.takeLast(20) else l.file) + ":${l.line}:${l.col}"
        /** A Kotlin exception from running script, for the log: the exception, its top Kotlin frames and, if known, the JS stack it came from. */
        fun describeFault(e: Throwable): String {
            val cause = (e as? EngineFault)?.cause ?: e
            val frames = cause.stackTrace.take(4).joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}(${it.fileName}:${it.lineNumber})" }
            val js = (e as? EngineFault)?.jsStack?.take(3)?.joinToString(" < ") { if (it.fn.isEmpty()) short(it) else "${it.fn} (${short(it)})" }
            return "$cause [$frames]" + if (js.isNullOrEmpty()) "" else " at $js"
        }
        /** Error lines logged per page; later ones are only counted. */
        const val MAX_ERROR_LINES = 20
        val MAX_CONSOLE_LINES = System.getenv("PALLADIUM_CONSOLE_LINES")?.toIntOrNull() ?: 50   // the env var is for diagnosing a page with LoadProfile
        /** A live page's `load` waits at most this long for scripts inserted during the load; later ones run when they arrive. */
        const val LIVE_LOAD_WAIT_MS = 3000L
        /** In a live page, timers due within this much virtual time after `load` run before the first paint. */
        const val INITIAL_DRAIN_MS = 100L
        const val FRAME_MS = 16L
        const val MIN_REDRAW_MS = 16L
        const val SLICE_NANOS = 12_000_000L
        /** A frame's load waits this much longer than a page's for its first turn on the shared script thread (the page's own scripts run first). */
        const val FRAME_QUEUE_MS = 20_000L
        /** A click waits at most this long for the script thread to become free, then goes ahead without page scripts. */
        const val CLICK_QUEUE_MS = 300L
        /** Longest a click handler may run (the tap's default action waits for it). */
        const val CLICK_BUDGET_MS = 1000L
        /** A started click handler with no answer after this long (stuck in an engine call the budget can't stop): the default action goes ahead. */
        const val CLICK_STALL_MS = 4000L
        /** A load script taking this long gets a `js: slow script` line (at most [MAX_SLOW_LINES] per page). */
        const val SLOW_SCRIPT_MS = 200L
        const val MAX_SLOW_LINES = 10
        /** A timer, event or frame callback this long gets a `js: slow timer` style line. */
        const val SLOW_CALLBACK_MS = 800L
        /** Fires the click timeouts: one daemon thread for all pages, so nothing waits for an answer from the script thread. */
        private val timeouts = ScheduledThreadPoolExecutor(1) { r -> Memory.guard(Thread(r, "palladium-timeout")).also { it.isDaemon = true } }.also { it.removeOnCancelPolicy = true }
    }
}
