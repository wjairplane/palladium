package app.palladium.engine.js

/**
 * Diagnostic JS-level sampling profiler: `-Dpalladium.jssample=<ms>` (desktop tools) samples the script frames of every VM that is running
 * (all windows, frames and workers) and prints the hottest functions and call chains at exit. The position of a frame is the last pc stored
 * in it (calls, property reads and throws store it), so lines are approximate; the function (file:line:col of its first op) is exact.
 * Off by default: a VM registers (and is kept alive, a diagnostic only) just when the property is set.
 */
object JsSampler {
    private val period = System.getProperty("palladium.jssample")?.toLongOrNull()
    val enabled get() = period != null
    private val vms = java.util.concurrent.CopyOnWriteArrayList<VM>()
    private val t0 = System.nanoTime(); private val timeline = java.util.TreeMap<Long, IntArray>()
    private val self = HashMap<String, Int>(); private val chains = HashMap<String, Int>(); private var total = 0
    @Synchronized fun register(vm: VM) {
        if (period == null) return
        if (vms.isEmpty()) {
            Thread {
                while (true) { Thread.sleep(period); sample() }
            }.also { it.isDaemon = true; it.name = "js-sampler"; it.start() }
            Runtime.getRuntime().addShutdownHook(Thread { dump() })
        }
        vms.add(vm)
    }
    private fun sample() {
        for (r in vms) {
            val vm = r
            try {
                var f = vm.currentFrame ?: continue
                val tag = if (vm.realm.global.hasOwn("importScripts")) "W " else "P "
                val names = ArrayList<String>()
                var n = 0
                var g: Frame? = f
                while (g != null && n++ < 6) {
                    val c = g.code
                    names.add((c.name.ifEmpty { "anon" }) + "@" + c.fileName.substringAfterLast('/').take(14) + ":" + (if (c.lines.size >= 3) c.lines[1] else 0) + ":" + (if (c.lines.size >= 3) c.lines[2] else 0))
                    g = g.caller ?: g.outer
                }
                synchronized(this) {
                    total++
                    timeline.getOrPut((System.nanoTime() - t0) / 500_000_000L) { IntArray(2) }[if (tag == "W ") 0 else 1]++
                    self.merge(tag + names[0] + " pc~" + f.code.lineAt(maxOf(f.pc - 1, 0)) + ":" + f.code.colAt(maxOf(f.pc - 1, 0)), 1, Int::plus)
                    chains.merge(tag + names.take(4).joinToString(" < "), 1, Int::plus)
                }
            } catch (e: Throwable) {}
        }
    }
    @Synchronized fun dump() {
        System.err.println("---- js sampler: $total samples")
        System.err.println("timeline (0.5 s buckets, worker/page samples): " + timeline.entries.joinToString(" ") { "${it.key * 0.5}:${it.value[0]}/${it.value[1]}" })
        self.entries.sortedByDescending { it.value }.take(25).forEach { System.err.println("%6d self  %s".format(it.value, it.key)) }
        chains.entries.sortedByDescending { it.value }.take(15).forEach { System.err.println("%6d chain %s".format(it.value, it.key)) }
    }
}
