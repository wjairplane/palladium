package app.palladium.engine.page

import java.lang.ref.WeakReference
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A sampling profiler for slow page loads and slow layouts on a device, where no other profiler is at hand: while a [Session] is
 * open, a sampler thread reads the stacks of the engine's registered threads ([watch]: loader, layout, script, early show) every
 * [intervalMs] and counts, per thread, the top frame ("self") and every engine frame on the stack ("inclusive"). A slow session
 * ends in a short report in the log ([report]). When no session is open the sampler sleeps on a monitor: nothing runs.
 * Off unless [enabled]; the app turns it on (debug/preview builds by default, a setting in Settings).
 */
object Profiler {
    @Volatile var enabled = false
    @Volatile var intervalMs = 15L
    /** Device and runtime facts for the report's first line (the app: model, Android version, debuggable). */
    @Volatile var describeRuntime: () -> String = { "" }
    /** Garbage collections so far as (count, total ms[, blocking count, blocking ms]), or null where the runtime doesn't say. */
    @Volatile var gcStats: () -> LongArray? = { null }
    /** Bytes the whole process has allocated so far, or -1 where the runtime doesn't say (ART: art.gc.bytes-allocated). */
    @Volatile var allocatedBytes: () -> Long = { -1L }
    /** Bytes the calling thread has allocated so far, or -1 where the runtime can't say (a desktop JVM can; ART can't cheaply). */
    @Volatile var threadAllocatedBytes: () -> Long = { -1L }
    /** Device state for the report's header (the app: power-saving mode, thermal status, how long the process has run), or "". */
    @Volatile var deviceState: () -> String = { "" }
    /** Loads profiled so far in this process: the first loads of a fresh install run in a cold JIT and are slower than the later ones. */
    @Volatile internal var loadsSeen = 0
    /** Reports left for this process: a long session of slow pages shouldn't fill the log with them. */
    @Volatile var reportsLeft = 40

    /** Tests only: called at the start of every sampling tick on the sampler thread (to inject an OutOfMemoryError). */
    @Volatile internal var tickHook: (() -> Unit)? = null
    /** Times the sampler stopped itself after an error or an OutOfMemoryError; two strikes and sampling is off for the process. */
    @Volatile internal var samplerFailures = 0
    /** Sampling needs a few KB per tick and a stack trace per watched thread: it never runs when the heap is nearly full (see [Memory.underPressure]). */
    @Volatile internal var forceTight: Boolean? = null
    internal fun memoryTight() = forceTight ?: Memory.underPressure()

    /** Tests only: forget the process-wide state (failures, forced heap state, the pending notice, the hook). */
    internal fun resetForTests() { enabled = false; tickHook = null; forceTight = null; samplerFailures = 0; notice = null }

    /** A line for the next [end] to hand out: the sampler has no log of its own. */
    @Volatile private var notice: String? = null

    private val threads = CopyOnWriteArrayList<WeakReference<Thread>>()
    private val sessions = CopyOnWriteArrayList<Session>()
    private val lock = Object()
    private var sampler: Thread? = null

    /** Sample [t] while sessions are open (until it dies). */
    fun watch(t: Thread) { threads.removeAll { it.get().let { x -> x == null || x.state == Thread.State.TERMINATED } }; threads.add(WeakReference(t)) }

    private const val PROBE_ROUNDS = 3_000_000
    @Volatile private var probeSink = 0
    /**
     * Times a fixed amount of work ([PROBE_ROUNDS] rounds of integer mixing and a small allocation every 64th) on the calling thread, in ms.
     * The amount never changes, so two figures compare directly: a load that is 3x slower with the same probe time has slower code or more
     * work; a probe that is 3x slower says the device itself was slower during that load (thermal limit, power saving, a cold JIT, other apps).
     */
    fun cpuProbeMs(): Double {
        val t0 = System.nanoTime()
        var x = -1640531527; var sum = 0
        val ring = arrayOfNulls<IntArray>(256)
        for (i in 0 until PROBE_ROUNDS) {
            x = x xor (x shl 13); x = x xor (x ushr 17); x = x xor (x shl 5)
            sum += x
            if (i and 63 == 0) { val v = x; ring[(i shr 6) and 255] = IntArray(8) { v + it } }
        }
        probeSink = sum + (ring[1]?.size ?: 0)
        return (System.nanoTime() - t0) / 1e6
    }

    class Session internal constructor(val what: String, internal val probeStartMs: Double = -1.0, internal val loadNo: Int = 0) {
        internal val startNanos = System.nanoTime()
        internal val perThread = HashMap<String, ThreadSamples>()
        internal var ticks = 0
        /** Samples were thrown away (memory ran short): no report. */
        @Volatile internal var lost = false
        internal val gc0 = gcStats()
        internal val alloc0 = allocatedBytes()
        @Volatile internal var open = true
        val elapsedMs get() = (System.nanoTime() - startNanos) / 1_000_000
    }
    internal class ThreadSamples { var samples = 0; var running = 0; val self = HashMap<String, Int>(); val engineSelf = HashMap<String, Int>(); val incl = HashMap<String, Int>(); val inclPos = HashMap<String, Long>() }

    /** Open a session (null when off); close it with [end]. */
    fun begin(what: String): Session? {
        if (!enabled || samplerFailures >= 2 || memoryTight()) return null
        // a load's header says how fast this device was just before it (and after it, in the report): see cpuProbeMs
        val isLoad = what.startsWith("load")
        val probe = if (isLoad) cpuProbeMs() else -1.0
        val s = Session(what, probe, if (isLoad) ++loadsSeen else 0)
        sessions.add(s)
        synchronized(lock) {
            if (sampler == null) sampler = Thread({ loop() }, "palladium-profiler").also { it.isDaemon = true; it.priority = Thread.MAX_PRIORITY; it.start() }
            lock.notifyAll()
        }
        return s
    }

    /** Close [s]; the report's lines (empty when [s] is null or took less than [minMs]). */
    fun end(s: Session?, minMs: Long, counters: List<String> = emptyList()): List<String> {
        s ?: return emptyList()
        s.open = false; sessions.remove(s)
        val note = if (minMs == Long.MAX_VALUE) emptyList() else notice?.also { notice = null }?.let { listOf(it) } ?: emptyList()
        if (s.elapsedMs < minMs || reportsLeft <= 0 || s.lost || memoryTight()) { synchronized(s) { s.perThread.clear() }; return note }
        reportsLeft--
        // building the report allocates: with no room for it the load simply has no profile line
        return note + try { synchronized(s) { report(s, counters) } } catch (e: OutOfMemoryError) { synchronized(s) { s.perThread.clear() }; emptyList() }
    }

    /** Throw away what every open session has sampled so far (memory is short, or the sampler failed): their reports are skipped. */
    private fun dropSamples() {
        for (s in sessions) { s.lost = true; try { synchronized(s) { s.perThread.clear() } } catch (e: Throwable) {} }
    }

    /**
     * The sampler's thread. It must never take the app down: under memory pressure it frees what it holds and sleeps until the heap
     * recovers; on any error (an OutOfMemoryError while reading a stack trace, say) it frees its buffers, ends the sessions' samples
     * and stops itself (a later [begin] starts a new sampler, unless that was the second failure).
     */
    private fun loop() {
        try {
            while (true) {
                synchronized(lock) { while (sessions.isEmpty()) lock.wait() }
                if (memoryTight()) { dropSamples(); Thread.sleep(1000); continue }
                tick()
            }
        } catch (e: InterruptedException) {
        } catch (e: Throwable) {
            // the failure count is published last: whoever sees it may then rely on the notice and the cleanup being in place
            val failures = samplerFailures + 1
            dropSamples()
            threads.clear()
            synchronized(lock) { sampler = null }
            notice = "profiler: stopped after ${e.javaClass.simpleName}" + if (failures >= 2) ", off for this process" else ""
            samplerFailures = failures
        }
    }

    private fun tick() {
        val t0 = System.nanoTime()
        tickHook?.invoke()
        for (ref in threads) {
            val t = ref.get() ?: continue
            if (!t.isAlive) continue
            val st = t.stackTrace   // one thread suspended briefly; not getAllStackTraces, which stops them all
            val running = t.state == Thread.State.RUNNABLE && st.isNotEmpty() && !waiting(st[0])
            for (s in sessions) synchronized(s) {
                val ts = s.perThread.getOrPut(t.name) { ThreadSamples() }
                ts.samples++
                if (running) {
                    ts.running++
                    ts.self.merge(frame(st[0], true), 1, Int::plus)
                    st.firstOrNull { it.className.startsWith(ENGINE) }?.let { ts.engineSelf.merge(frame(it, true), 1, Int::plus) }
                    val seen = HashSet<String>()
                    for (i in st.indices) { val f = st[i]; if (f.className.startsWith(ENGINE)) { val k = frame(f, false); if (seen.add(k)) { ts.incl.merge(k, 1, Int::plus); ts.inclPos.merge(k, i.toLong(), Long::plus) } } }
                }
            }
        }
        for (s in sessions) synchronized(s) { s.ticks++ }
        val spent = (System.nanoTime() - t0) / 1_000_000
        Thread.sleep(maxOf(1L, intervalMs - spent))
    }

    /** Native or parked: a RUNNABLE state that is really waiting (socket reads, Object.wait on some runtimes). */
    private fun waiting(f: StackTraceElement) = f.methodName.let { it == "park" || it == "wait" || it == "sleep" || it == "socketRead0" || it == "read" && f.className.contains("Socket") || it == "accept" || it == "epollWait" }

    private const val ENGINE = "app.palladium."
    private fun frame(f: StackTraceElement, line: Boolean): String {
        val c = f.className.substringAfterLast('.').let { if (line) it else it.substringBefore('$') }
        return if (line) "$c.${f.methodName}:${f.lineNumber}" else "$c.${f.methodName}"
    }

    /**
     * The report, compact: a header (time, samples, device, heap, GC count and time with its share of the session, bytes allocated),
     * the [counters], then per thread three lines: top frames, top engine frames, and the inclusive engine frames, where synthetic
     * frames (lambdas, invoke) are left out and frames with the same share are one call chain ("A < B < C"), as they nearly always are.
     */
    private fun report(s: Session, counters: List<String>): List<String> {
        val out = ArrayList<String>()
        val gc1 = gcStats(); val gc0 = s.gc0
        val ms = s.elapsedMs
        val gc = if (gc0 != null && gc1 != null) {
            val t = gc1[1] - gc0[1]
            ", ${gc1[0] - gc0[0]} GCs $t ms (${t * 100 / maxOf(1L, ms)}% of it)" + if (gc1.size >= 4 && gc0.size >= 4) ", ${gc1[2] - gc0[2]} blocking ${gc1[3] - gc0[3]} ms" else ""
        } else ""
        val a1 = allocatedBytes()
        val alloc = if (a1 >= 0 && s.alloc0 >= 0) ", ${(a1 - s.alloc0) shr 20} MB allocated" else ""
        val rt = Runtime.getRuntime()
        val probe = if (s.probeStartMs >= 0) ", load #${s.loadNo} of this process, cpu probe %.0f ms before and %.0f ms after".format(s.probeStartMs, cpuProbeMs()) else ""
        val device = deviceState().let { if (it.isEmpty()) "" else ", $it" }
        out.add("profile: ${s.what} $ms ms, ${s.ticks} samples every $intervalMs ms; ${describeRuntime()}, ${rt.availableProcessors()} cores, heap ${(rt.totalMemory() - rt.freeMemory()) shr 20}/${rt.maxMemory() shr 20} MB$gc$alloc$probe$device")
        for (c in counters) out.add("profile: $c")
        for ((name, ts) in s.perThread.entries.sortedByDescending { it.value.running }) {
            if (ts.running == 0) continue
            fun pct(v: Int) = v * 100 / ts.running
            fun top(m: Map<String, Int>, n: Int) = m.entries.sortedByDescending { it.value }.take(n).filter { pct(it.value) > 0 }.joinToString(" | ") { "${pct(it.value)}% ${it.key}" }
            out.add("profile: $name ${ts.running}/${ts.samples} samples running (${ts.running * 100 / maxOf(1, ts.samples)}%); self: " + top(ts.self, 8))
            out.add("profile: $name self in engine: " + top(ts.engineSelf, 8))
            // inclusive: chains of frames with one share, outermost first (by average stack position)
            val groups = ts.incl.entries.filter { !synthetic(it.key) && pct(it.value) >= 2 }.groupBy { it.value }.entries.sortedByDescending { it.key }.take(12)   // exactly the same count: one call chain
            out.add("profile: $name inclusive: " + groups.joinToString(" | ") { (n, l) -> "${pct(n)}% " + l.sortedByDescending { (ts.inclPos[it.key] ?: 0L).toDouble() / it.value }.joinToString(" < ") { it.key }.let { c -> if (c.length > 160) c.take(157) + "..." else c } })
        }
        return out
    }
    private fun synthetic(k: String) = k.contains("\$r8\$") || k.contains("lambda") || k.endsWith(".invoke")

    private const val TOP = 15
}
