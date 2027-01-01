package app.palladium.engine.page

import app.palladium.engine.js.CompiledScripts

/**
 * The heap's state and what to do when it runs short, so that one page can't take the whole app down. Every cache in the engine is
 * bounded on its own (see the README's "Memory" paragraph); this is the last line: past [PRESSURE] of the heap after a layout, or on an
 * OutOfMemoryError in a layout, a load or an image decode, the caches are dropped and, if that doesn't help, the page's scripts stop.
 */
object Memory {
    /** Fraction of the heap's limit above which the scripts of the pages stop if dropping the caches and collecting did not bring it down. */
    const val PRESSURE = 0.85
    /**
     * Fraction above which the caches are dropped and the heap collected, checked by the watcher thread every [WATCH_MS] (and after a layout), so a
     * heap that is nearly full never has to thrash through seconds of blocking collections first (the tablet: 16 s, 50 blocking GCs, before the
     * first layout of the next page could run the check).
     */
    const val SOFT = 0.80
    /**
     * Fraction above which a blocking collection since the last look also starts a relief (the runtime says it is struggling). Measured after
     * the collection, so it needs real pressure: a blocking GC in a heap that is mostly free is no reason to throw caches away.
     */
    const val BLOCKING_GC_FROM = 0.70
    const val WATCH_MS = 250L
    private const val MIN_GAP_MS = 5_000L
    /** No explicit collection starts within this long of the end of the previous one (leaving a page, a relief). */
    @JvmField @Volatile var gcCooldownMs = 3_000L
    /** The next relief may start [MIN_GAP_MS] after this one ends. */
    @Volatile private var lastRelief = 0L

    /** Tests only: what [usedMb]/[maxMb] answer instead of the runtime's figures. */
    @Volatile internal var usedOverrideMb: Long? = null
    @Volatile internal var maxOverrideMb: Long? = null

    fun usedMb(): Long = usedOverrideMb ?: Runtime.getRuntime().let { r -> (r.totalMemory() - r.freeMemory()) shr 20 }
    fun maxMb(): Long = maxOverrideMb ?: (Runtime.getRuntime().maxMemory() shr 20)
    /** "heap 182/512 MB", for the log. */
    fun heap(): String = "heap ${usedMb()}/${maxMb()} MB"

    @Volatile private var low = Long.MAX_VALUE
    /**
     * Remembers the heap in use now. Android's Runtime says only what is in use at this moment (garbage included), so the lowest figure
     * seen between two loads (noted at each load's start and end and after every layout) stands in for "after a GC": it is close to what
     * the open page and the shared caches really hold, where the figure at the end of a load is mostly garbage the collector hasn't taken yet.
     */
    fun note() { val u = usedMb(); if (u < low) low = u }
    /** "heap 193/512 MB, low 150 MB since the last load" for the `load:` line; starts the next interval. */
    fun loadHeap(): String { note(); val l = low; low = Long.MAX_VALUE; return "${heap()}, low $l MB since the last load" }
    fun underPressure(): Boolean = above(PRESSURE)
    private fun above(fraction: Double): Boolean = usedMb() > maxMb() * fraction

    /** Heap in use (MB) above which leaving a page asks for a collection. */
    @JvmField @Volatile var collectAfterRetireMb = 96L
    @JvmField @Volatile var collections = 0
    /**
     * A page was just retired: its objects are garbage now, but a runtime that collects lazily (ART) keeps them until the heap fills up,
     * so the next page's load starts on top of them and the guard reacts to garbage ("caches dropped", 445 -> 96 MB). One collection
     * here, on the retiring thread, frees them at once without dropping any cache the new page needs.
     */
    fun collectAfterRetire() {
        if (usedMb() < collectAfterRetireMb) return
        if (!cleanupRunning.compareAndSet(false, true)) return
        try {
            if (System.currentTimeMillis() - lastGcEnd < gcCooldownMs || usedMb() < collectAfterRetireMb) return
            collect()
            lastBlocking = blockingGcs()
            collections++
        } finally {
            note()
            cleanupRunning.set(false)
        }
    }

    /** Explicit collections asked for by the engine so far (tests and the log: leaving a page asks for one at most). */
    @JvmField @Volatile var explicitGcs = 0
    @Volatile private var lastGcEnd = 0L
    private val cleanupRunning = java.util.concurrent.atomic.AtomicBoolean()
    /**
     * The only place that calls `System.gc()`. The caller owns [cleanupRunning]: on ART an explicit
     * collection is a blocking one (about 350 ms at 300 MB) and a page with ten frames used to ask for one per frame, twice (57 blocking GCs,
     * 19 s). Callers update the blocking-GC baseline afterwards so [watchOnce] doesn't react to the engine's own collection.
     */
    private fun collect(): Long {
        explicitGcs++
        val start = System.nanoTime()
        try {
            System.gc()
            return (System.nanoTime() - start) / 1_000_000
        } finally {
            lastGcEnd = System.currentTimeMillis()
        }
    }

    /** Caches that belong to no page: the compiled scripts and the text-pieces cache shared by all pages. */
    fun dropShared() { Intern.clear(); CompiledScripts.clear(); app.palladium.engine.paint.SvgCache.clear(); app.palladium.engine.layout.TextUtil.clearCache() }

    /**
     * Called after a layout of [page]. Above [SOFT], tries a relief.
     */
    fun check(page: Page) {
        note()
        if (above(SOFT)) relieveNow(page, softTrigger, SOFT, "layout", listOf(page))
    }

    private val softTrigger = "heap over ${(SOFT * 100).toInt()}%"
    private fun runtimeGcs(): LongArray? = try { Profiler.gcStats() } catch (_: Throwable) { null }
    /** Blocking collections the runtime has done so far, or -1 where it doesn't say (the app wires ART's counter through [Profiler.gcStats]). */
    private fun blockingGcs(): Long = runtimeGcs()?.getOrNull(2) ?: -1L
    @Volatile private var lastBlocking = -1L

    /**
     * One look at the heap, from the watcher thread (or a test): relieves when the heap is over [SOFT], or when the runtime did a blocking
     * collection since the last look and the heap is over [BLOCKING_GC_FROM] (the first sign of a collector that can't keep up: on ART every
     * allocation then waits for a collection). Returns true if it relieved.
     */
    internal fun watchOnce(): Boolean {
        note()
        if (cleanupRunning.get()) return false
        val bg = blockingGcs()
        val struggling = bg >= 0 && lastBlocking >= 0 && bg > lastBlocking && above(BLOCKING_GC_FROM)
        lastBlocking = bg
        val soft = above(SOFT)
        if (!soft && !struggling) return false
        val pages = pagesInUse()
        if (pages.isEmpty()) return false
        val trigger = if (soft) softTrigger else "a blocking GC at ${usedMb()} MB"
        val floor = if (struggling) BLOCKING_GC_FROM else SOFT
        return relieveNow(pages.first(), trigger, floor, "watcher", pages)
    }

    /** The pages of every registered tab that are shown or loading. */
    private fun pagesInUse(): List<Page> = victims.mapNotNull { it.get() }.flatMap { try { it.pagesInUse() } catch (_: Throwable) { emptyList() } }.distinct()

    /**
     * Drops rebuildable caches and collects only if the runtime hasn't freed enough memory in the meantime.
     * If the heap is still over [PRESSURE] the pages' scripts are the likely
     * cause (they keep growing while the page itself is bounded), so they stop and the pages stay as they are.
     */
    private fun relieveNow(page: Page, trigger: String, floor: Double, source: String, pages: List<Page>): Boolean {
        if (System.currentTimeMillis() - lastRelief < MIN_GAP_MS || !cleanupRunning.compareAndSet(false, true)) return false
        try {
            // A natural collection can finish while the pages are enumerated or their caches are being dropped.
            if (System.currentTimeMillis() - lastRelief < MIN_GAP_MS || !above(floor)) return false
            val before = heap()
            val statsBefore = runtimeGcs()
            val start = System.nanoTime()
            lastRelief = System.currentTimeMillis()
            for (p in pages) p.dropCaches()
            val cacheMs = (System.nanoTime() - start) / 1_000_000
            val gcMs = if (above(floor)) collect() else null
            val statsAfter = runtimeGcs()
            lastBlocking = statsAfter?.getOrNull(2) ?: -1L
            note()
            val stillFull = gcMs != null && underPressure()
            val after = heap()
            if (stillFull) {
                for (p in pages) { p.stopScripts(); p.dropCaches() }
            }
            val gc = if (gcMs != null) "GC $gcMs ms" else "GC skipped, heap recovered"
            val timings = " (cache drop $cacheMs ms, $gc, $source${gcDelta(statsBefore, statsAfter)})"
            val stopped = if (stillFull) ": this page's scripts are stopped" else ""
            page.platform.log("memory: $before ($trigger), caches dropped, now $after$stopped$timings")
            // A cache-only relief must be allowed to escalate promptly if fresh allocations fill the heap again.
            lastRelief = if (gcMs != null) System.currentTimeMillis() else 0L
            return true
        } finally {
            cleanupRunning.set(false)
        }
    }

    /** Process-wide runtime counters span cache dropping and the collection call. They don't measure UI pauses. */
    private fun gcDelta(before: LongArray?, after: LongArray?): String {
        if (before == null || after == null || before.size < 2 || after.size < 2) return ""
        val total = ", runtime GC ${after[0] - before[0]}/${after[1] - before[1]} ms"
        if (before.size < 4 || after.size < 4) return total
        return "$total, blocking GC ${after[2] - before[2]}/${after[3] - before[3]} ms"
    }

    /** Tests only: the watcher thread looks at nothing (a test calls [watchOnce] itself). */
    @Volatile internal var watchPaused = false
    /** Tests only: forget the relief time, the blocking-GC baseline and the overrides. */
    internal fun resetForTests() { lastRelief = 0L; lastGcEnd = 0L; gcCooldownMs = 3_000L; lastBlocking = -1L; usedOverrideMb = null; maxOverrideMb = null; watchPaused = false }
    @Volatile private var watcher: Thread? = null
    private fun ensureWatcher() {
        if (watcher?.isAlive == true) return
        synchronized(this) {
            if (watcher?.isAlive == true) return
            watcher = guard(Thread({
                try {
                    while (victims.any { it.get() != null }) {
                        try { if (!watchPaused) watchOnce() } catch (e: OutOfMemoryError) { dropShared() } catch (_: Exception) {}
                        Thread.sleep(WATCH_MS)
                    }
                } catch (_: InterruptedException) {}
            }, "palladium-memwatch")).also { it.isDaemon = true; it.start() }
        }
    }

    // ---- an OutOfMemoryError that ends an engine thread must not end the app
    /** Something that can stop its running pages when memory runs out (a [app.palladium.engine.browser.Tab]). */
    interface Victim { fun outOfMemory(where: String); /** The tab's shown page and the one it is loading. */ fun pagesInUse(): List<Page> = emptyList() }
    private val victims = java.util.concurrent.CopyOnWriteArrayList<java.lang.ref.WeakReference<Victim>>()
    fun register(v: Victim) { victims.removeAll { it.get() == null }; victims.add(java.lang.ref.WeakReference(v)); ensureWatcher() }
    fun unregister(v: Victim) { victims.removeAll { it.get().let { x -> x == null || x === v } } }
    /** OutOfMemoryError (or one as the cause) in [e]. */
    fun isOom(e: Throwable): Boolean = generateSequence(e) { it.cause }.take(8).any { it is OutOfMemoryError }

    /**
     * An engine thread died of [e]. An OutOfMemoryError is contained: the shared caches are dropped and every registered tab stops its
     * pages' scripts (the page that grew too big is among them); the thread is gone, the app is not. Anything else goes on to the
     * process's default handler (the app's crash report), as it would without a guard.
     */
    fun threadFault(t: Thread, e: Throwable) {
        if (!isOom(e)) { Thread.getDefaultUncaughtExceptionHandler()?.uncaughtException(t, e); return }
        containOutOfMemory("thread ${t.name}")
    }

    /** Free what can be freed and stop the scripts of every live page; the tabs tell their listeners. */
    fun containOutOfMemory(where: String) {
        try { dropShared() } catch (_: Throwable) {}
        for (r in victims) try { r.get()?.outOfMemory(where) } catch (_: Throwable) {}
    }

    /** Make [t]'s uncaught OutOfMemoryError a contained event ([threadFault]); returns [t]. */
    fun <T : Thread> guard(t: T): T { t.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { th, e -> threadFault(th, e) }; return t }

    /** An OutOfMemoryError was caught in [where] on [page]: free what can be freed and stop its scripts. */
    fun outOfMemory(page: Page, where: String) {
        page.platform.log("memory: out of memory in $where (${heap()}): caches dropped, this page's scripts are stopped")
        page.stopScripts()
        page.dropCaches()
        lastRelief = System.currentTimeMillis()
    }
}
