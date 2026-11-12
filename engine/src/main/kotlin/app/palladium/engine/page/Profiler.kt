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
    /** Garbage collections so far as (count, total ms), or null where the runtime doesn't say. */
    @Volatile var gcStats: () -> LongArray? = { null }

    private val threads = CopyOnWriteArrayList<WeakReference<Thread>>()
    private val sessions = CopyOnWriteArrayList<Session>()
    private val lock = Object()
    private var sampler: Thread? = null

    /** Sample [t] while sessions are open (until it dies). */
    fun watch(t: Thread) { threads.removeAll { it.get().let { x -> x == null || x.state == Thread.State.TERMINATED } }; threads.add(WeakReference(t)) }

    class Session internal constructor(val what: String) {
        internal val startNanos = System.nanoTime()
        internal val perThread = HashMap<String, ThreadSamples>()
        internal var ticks = 0
        internal val gc0 = gcStats()
        @Volatile internal var open = true
        val elapsedMs get() = (System.nanoTime() - startNanos) / 1_000_000
    }
    internal class ThreadSamples { var samples = 0; var running = 0; val self = HashMap<String, Int>(); val engineSelf = HashMap<String, Int>(); val incl = HashMap<String, Int>() }

    /** Open a session (null when off); close it with [end]. */
    fun begin(what: String): Session? {
        if (!enabled) return null
        val s = Session(what)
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
        if (s.elapsedMs < minMs) return emptyList()
        return synchronized(s) { report(s, counters) }
    }

    private fun loop() {
        while (true) {
            synchronized(lock) { while (sessions.isEmpty()) lock.wait() }
            val t0 = System.nanoTime()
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
                    for (f in st) if (f.className.startsWith(ENGINE)) { val k = frame(f, false); if (seen.add(k)) ts.incl.merge(k, 1, Int::plus) }
                    }
                }
            }
            for (s in sessions) synchronized(s) { s.ticks++ }
            val spent = (System.nanoTime() - t0) / 1_000_000
            try { Thread.sleep(maxOf(1L, intervalMs - spent)) } catch (e: InterruptedException) { return }
        }
    }

    /** Native or parked: a RUNNABLE state that is really waiting (socket reads, Object.wait on some runtimes). */
    private fun waiting(f: StackTraceElement) = f.methodName.let { it == "park" || it == "wait" || it == "sleep" || it == "socketRead0" || it == "read" && f.className.contains("Socket") || it == "accept" || it == "epollWait" }

    private const val ENGINE = "app.palladium."
    private fun frame(f: StackTraceElement, line: Boolean): String {
        val c = f.className.substringAfterLast('.').let { if (line) it else it.substringBefore('$') }
        return if (line) "$c.${f.methodName}:${f.lineNumber}" else "$c.${f.methodName}"
    }

    private fun report(s: Session, counters: List<String>): List<String> {
        val out = ArrayList<String>()
        val gc1 = gcStats(); val gc0 = s.gc0
        val gc = if (gc0 != null && gc1 != null) ", ${gc1[0] - gc0[0]} GCs ${gc1[1] - gc0[1]} ms" else ""
        val rt = Runtime.getRuntime()
        out.add("profile: ${s.what} ${s.elapsedMs} ms, ${s.ticks} samples every $intervalMs ms; ${describeRuntime()}, ${rt.availableProcessors()} cores, heap ${(rt.totalMemory() - rt.freeMemory()) shr 20}/${rt.maxMemory() shr 20} MB$gc")
        for (c in counters) out.add("profile: $c")
        for ((name, ts) in s.perThread.entries.sortedByDescending { it.value.running }) {
            if (ts.running == 0) continue
            val sb = StringBuilder("profile: thread $name ${ts.running}/${ts.samples} samples running (${ts.running * 100 / maxOf(1, ts.samples)}%)")
            fun top(title: String, m: Map<String, Int>, n: Int) {
                sb.append("\n  ").append(title).append(':')
                for ((k, v) in m.entries.sortedByDescending { it.value }.take(n)) sb.append("\n   ").append(String.format(java.util.Locale.US, "%3d%% ", v * 100 / ts.running)).append(k)
            }
            top("self", ts.self, TOP); top("self in engine", ts.engineSelf, 8); top("inclusive", ts.incl, TOP)
            out.add(sb.toString().take(3900))
        }
        return out
    }
    private const val TOP = 15
}
