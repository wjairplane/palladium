package app.palladium.engine.page

import app.palladium.engine.js.CompiledScripts

/**
 * The heap's state and what to do when it runs short, so that one page can't take the whole app down. Every cache in the engine is
 * bounded on its own (see the README's "Memory" paragraph); this is the last line: past [PRESSURE] of the heap after a layout, or on an
 * OutOfMemoryError in a layout, a load or an image decode, the caches are dropped and, if that doesn't help, the page's scripts stop.
 */
object Memory {
    /** Fraction of the heap's limit above which a layout starts relieving. */
    const val PRESSURE = 0.85
    private const val MIN_GAP_MS = 5_000L
    @Volatile private var lastRelief = 0L

    fun usedMb(): Long { val r = Runtime.getRuntime(); return (r.totalMemory() - r.freeMemory()) shr 20 }
    fun maxMb(): Long = Runtime.getRuntime().maxMemory() shr 20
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
        collections++
        System.gc()
        note()
    }

    /** Caches that belong to no page: the compiled scripts and the text-pieces cache shared by all pages. */
    fun dropShared() { Intern.clear(); CompiledScripts.clear(); app.palladium.engine.paint.SvgCache.clear(); app.palladium.engine.layout.TextUtil.clearCache() }

    /**
     * Called after a layout of [page]. Returns without doing anything below [PRESSURE] (and at most once per 5 s). Above it: drop the
     * caches and collect; if the heap is still over [PRESSURE] the page's scripts are the likely cause (they keep growing while the page
     * itself is bounded), so they stop and the page stays as it is.
     */
    fun check(page: Page) {
        note()
        if (!underPressure()) return
        val now = System.currentTimeMillis()
        synchronized(this) { if (now - lastRelief < MIN_GAP_MS) return; lastRelief = now }
        val before = heap()
        page.dropCaches()
        System.gc()
        if (underPressure()) {
            page.platform.log("memory: $before, after dropping caches and collecting ${heap()}: this page's scripts are stopped")
            page.stopScripts()
            page.dropCaches(); System.gc()
        } else page.platform.log("memory: $before, caches dropped, now ${heap()}")
    }

    // ---- an OutOfMemoryError that ends an engine thread must not end the app
    /** Something that can stop its running pages when memory runs out (a [app.palladium.engine.browser.Tab]). */
    interface Victim { fun outOfMemory(where: String) }
    private val victims = java.util.concurrent.CopyOnWriteArrayList<java.lang.ref.WeakReference<Victim>>()
    fun register(v: Victim) { victims.removeAll { it.get() == null }; victims.add(java.lang.ref.WeakReference(v)) }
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
