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
    /** Between two reliefs started by the watcher or a layout: if the last one did not help, the next may come sooner than [MIN_GAP_MS] only when nothing was freed. */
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
    fun underPressure(): Boolean = usedMb() > maxMb() * PRESSURE
    private fun overSoft(): Boolean = usedMb() > maxMb() * SOFT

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
        if (collect(gcCooldownMs)) collections++
        note()
    }

    /** Explicit collections asked for by the engine so far (tests and the log: leaving a page asks for one at most). */
    @JvmField @Volatile var explicitGcs = 0
    @Volatile private var lastGcEnd = 0L
    private val collecting = java.util.concurrent.atomic.AtomicBoolean()
    /**
     * The only place that calls `System.gc()`. One at a time and not within [cooldownMs] of the end of the last one: on ART an explicit
     * collection is a blocking one (about 350 ms at 300 MB) and a page with ten frames used to ask for one per frame, twice (57 blocking GCs,
     * 19 s). The runtime's blocking-GC counter is read again afterwards, so [watchOnce] doesn't take the engine's own collection for trouble.
     */
    private fun collect(cooldownMs: Long = 0L): Boolean {
        if (cooldownMs > 0 && System.currentTimeMillis() - lastGcEnd < cooldownMs) return false
        if (!collecting.compareAndSet(false, true)) return false
        try { explicitGcs++; System.gc() } finally { lastBlocking = blockingGcs(); lastGcEnd = System.currentTimeMillis(); collecting.set(false) }
        return true
    }

    /** Caches that belong to no page: the compiled scripts and the text-pieces cache shared by all pages. */
    fun dropShared() { Intern.clear(); CompiledScripts.clear(); app.palladium.engine.paint.SvgCache.clear(); app.palladium.engine.layout.TextUtil.clearCache() }

    /**
     * Called after a layout of [page]. Returns without doing anything below [SOFT] (and at most once per 5 s). Above it: [relieve].
     */
    fun check(page: Page) {
        note()
        if (!overSoft()) return
        relieveNow(page, "heap over ${(SOFT * 100).toInt()}%")
    }

    /** Blocking collections the runtime has done so far, or -1 where it doesn't say (the app wires ART's counter through [Profiler.gcStats]). */
    private fun blockingGcs(): Long = try { Profiler.gcStats()?.takeIf { it.size >= 4 }?.get(2) ?: -1L } catch (_: Throwable) { -1L }
    @Volatile private var lastBlocking = -1L

    /**
     * One look at the heap, from the watcher thread (or a test): relieves when the heap is over [SOFT], or when the runtime did a blocking
     * collection since the last look and the heap is over [BLOCKING_GC_FROM] (the first sign of a collector that can't keep up: on ART every
     * allocation then waits for a collection). Returns true if it relieved.
     */
    internal fun watchOnce(): Boolean {
        note()
        val bg = blockingGcs()
        val struggling = bg >= 0 && lastBlocking >= 0 && bg > lastBlocking && usedMb() > maxMb() * BLOCKING_GC_FROM
        lastBlocking = bg
        val trigger = when { overSoft() -> "heap over ${(SOFT * 100).toInt()}%"; struggling -> "a blocking GC at ${usedMb()} MB"; else -> return false }
        val pages = pagesInUse()
        if (pages.isEmpty()) return false
        return relieveNow(pages.first(), trigger, pages)
    }

    /** The pages of every registered tab that are shown or loading. */
    private fun pagesInUse(): List<Page> = victims.mapNotNull { it.get() }.flatMap { try { it.pagesInUse() } catch (_: Throwable) { emptyList() } }.distinct()

    /**
     * Drops the caches of [pages] and the shared ones and collects; if the heap is still over [PRESSURE] the pages' scripts are the likely
     * cause (they keep growing while the page itself is bounded), so they stop and the pages stay as they are. At most once per 5 s.
     */
    private fun relieveNow(page: Page, trigger: String, pages: List<Page> = listOf(page)): Boolean {
        val now = System.currentTimeMillis()
        synchronized(this) { if (now - lastRelief < MIN_GAP_MS || collecting.get()) return false; lastRelief = now }
        val before = heap()
        val start = System.nanoTime()
        for (p in pages) p.dropCaches()
        val gcStart = System.nanoTime()
        val collected = collect()
        val cacheMs = (gcStart - start) / 1_000_000
        val gc = if (collected) "GC ${(System.nanoTime() - gcStart) / 1_000_000} ms" else "GC already running"
        val timings = " (cache drop $cacheMs ms, $gc)"
        note()
        if (underPressure()) {
            page.platform.log("memory: $before ($trigger), caches dropped, now ${heap()}: this page's scripts are stopped$timings")
            for (p in pages) { p.stopScripts(); p.dropCaches() }
        } else page.platform.log("memory: $before ($trigger), caches dropped, now ${heap()}$timings")
        lastRelief = System.currentTimeMillis()   // the cooldown counts from the end of the relief, not its start
        lastBlocking = blockingGcs()
        return true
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
