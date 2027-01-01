package app.palladium.engine.selftest

/** What the runner needs from its surroundings: the tab, the clock, the screen and the report file. All calls come from the thread that calls the runner's tick/start/stop. */
interface SelfTestHost {
    /** Monotonic milliseconds (the timeouts and waits are measured on this). */
    fun uptimeMs(): Long
    /** Wall clock, for the times written in the report. */
    fun wallClockMs(): Long
    /** Start loading [url] in the tab under test. */
    fun startLoad(url: String)
    /** Like [startLoad] with the address of the page that "embeds" this one as the Referer (a step that needs one: YouTube's embed player refuses a request without). */
    fun startLoadFrom(url: String, referrer: String): Unit = startLoad(url)
    /** Save the visible page as [fileName] (a JPEG); false if it could not be done. */
    fun screenshot(fileName: String): Boolean
    fun heapUsedMb(): Long
    fun heapMaxMb(): Long
    /** Write the whole report text to its file (called after every step, so it survives the app being killed). */
    fun saveReport(text: String)

    // The actions of a plan. Each returns a short note for the report.
    fun reload(): String
    fun back(): String
    /** Current top-level URL, or null when unavailable. */
    fun currentUrl(): String? = null
    /** The tab hidden (true) or shown again, the way the app's onPause and onResume do it. */
    fun setHidden(hidden: Boolean): String
    fun scrollBy(px: Int): String
    /** Scroll to [fraction] (0..1) of the page's scrollable height. */
    fun scrollToFraction(fraction: Double): String
    /** Tap the first element matching one of [selectors] (tried in order) the way a finger would. */
    fun tapSelector(selectors: List<String>): String
    /** Like [tapSelector], at [fx], [fy] (0..1) of the element's box instead of its centre. */
    fun tapSelectorAt(selectors: List<String>, fx: Double, fy: Double): String = tapSelector(selectors)
    /** Tap a visible native Play control on the first matching media element, using the normal hit test. */
    fun tapMediaPlay(selectors: List<String>): String = "skipped: this host cannot tap media controls"
    /** Type [text] into the first field matching one of [selectors] (focus and input events as a keyboard would cause, no editor shown). */
    fun typeText(selectors: List<String>, text: String): String = "skipped: this host cannot type"
    /** Press [key] ("Enter") in the focused field: the page's key handlers, then the default action (submit). */
    fun pressKey(key: String): String = "skipped: this host cannot press keys"
    /** Whether the page's scripts are still live (timers pending). */
    fun scriptsLive(): String
    /** The tab's top-level URL and document title now (for the report's "final page" line); empty if the host can't say. */
    fun pageSummary(): String = ""
    /** Optional view and page dimensions at the end of the step. */
    fun viewportDiagnostics(): String = ""
    /** Optional memory observations made at the end of the step, with a one-based [stepIndex]. */
    fun stepMemoryDiagnostics(stepIndex: Int): String = ""
}

enum class SelfTestStop(val text: String) {
    USER("Stop was pressed"),
    BACK("Back was pressed"),
    BACKGROUND("the app went to the background")
}

enum class LoadOutcome { LOADED, TIMED_OUT, FAILED, NOT_FINISHED }

class SelfTestOutcome(
    val finished: Boolean, val stoppedAtStep: Int, val stopReason: SelfTestStop?, val stepsLoaded: Int, val totalSteps: Int,
    val scriptErrors: Int, val maxHeapMb: Long, val report: String,
) {
    val headline: String get() = (if (finished) "Self-test finished" else "Self-test stopped at step $stoppedAtStep") +
        ": $stepsLoaded/$totalSteps steps loaded, $scriptErrors errors, max heap $maxHeapMb MB"
}

/** What the report says about one step. */
class SelfTestStepResult(val index: Int, val step: SelfTestStep, val startedWallMs: Long) {
    var load = LoadOutcome.NOT_FINISHED
    var loadMs = 0L
    var loadError: String? = null
    var completed = false
    /** How much of the wait was over when the run was stopped (completed steps: the whole wait). */
    var waitedMs = 0L
    val lines = ArrayList<String>()
    var linesDropped = 0
    val shots = ArrayList<String>()
    val actions = ArrayList<String>()
    var oomCount = 0
    var heapUsedMb = -1L
    var heapMaxMb = -1L
    var peakHeapMb = -1L
    internal var viewportDiagnostics = ""
    internal var memoryDiagnostics = ""
    internal val oomNotes = ArrayList<String>()

    private fun message(l: String) = l.replace(TIME_PREFIX, "")
    val loadLine: String? get() = lines.lastOrNull { message(it).startsWith("load: ") && it.contains("total ") }
    val profileHeaders: List<String> get() = lines.filter { message(it).startsWith("profile: ") && it.contains(" samples every ") }
    val tapLines: List<String> get() = lines.filter { message(it).startsWith("tap:") }
    var scriptErrors = 0
        private set
    var frameErrors = 0
        private set

    // A load summary repeats earlier errors, but omits later callbacks. Track each live
    // document independently, including nested frame paths, even past the step log limit.
    private class ErrorCount(var shown: Int = 0, var total: Int = 0)
    private val documents = mutableMapOf<String, ErrorCount>()
    internal fun countErrors(line: String) {
        val m = message(line)
        val path = FRAME_PATH.find(m)?.value.orEmpty()
        val body = m.substring(path.length)
        if (!isError(body) && !body.startsWith("scripts: ")) return
        val doc = documents.getOrPut(path) { ErrorCount() }
        val count = when {
            body.startsWith("scripts: stopped") -> {
                documents.remove(path)
                doc.shown + (HIDDEN.find(body)?.groupValues?.get(1)?.toIntOrNull() ?: 0)
            }
            body.startsWith("scripts: ") -> {
                if (!body.contains(" found,")) return
                ERRORS.find(body)?.groupValues?.get(1)?.toIntOrNull() ?: return
            }
            else -> ++doc.shown
        }
        if (count <= doc.total) return
        scriptErrors += count - doc.total
        if (path.isNotEmpty()) frameErrors += count - doc.total
        doc.total = count
    }
    val flagged: List<String> get() = lines.filter { isFlagged(message(it)) } + oomNotes

    companion object {
        val TIME_PREFIX = Regex("^\\d\\d:\\d\\d:\\d\\d\\.\\d{3} ")
        private val ERRORS = Regex("(\\d+) errors?")
        private val FRAME_PATH = Regex("""^(?:\[frame \d+ [^\]]+\] )+""")
        private val HIDDEN = Regex("""(\d+) more errors not shown""")
        private fun isError(body: String) = body.startsWith("js error:") ||
            body.startsWith("js unhandled rejection:") || body.startsWith("js: engine error in ")
        fun isFlagged(m: String): Boolean {
            if (isError(m.replaceFirst(FRAME_PATH, ""))) return true
            val b = m.substringBefore(", url ")   // the page's URL on a load line is not a message
            return m.startsWith("memory:") || m.startsWith("watchdog:") || b.contains("script ran too long") ||
                b.contains("paused while the page is hidden") || b.contains("out of memory", ignoreCase = true) || b.contains("OutOfMemory") ||
                b.contains("crash", ignoreCase = true) || m.startsWith("scripts: stopped") || (b.contains("failed:") && (m.startsWith("paint") || m.startsWith("layout")))
        }
    }
}

/**
 * Runs the steps of [plan] in one tab, one after the other, and keeps the report. No threads and no sleeping: the host calls [tick]
 * every few hundred milliseconds, and [onLoadFinished], [onLoadFailed], [onOutOfMemory] and [onLogLine] from wherever the tab reports
 * them (any thread). [tick], [start] and [stop] belong to one thread (the UI thread); they call [host] and [onFinished].
 *
 * The report is rewritten after every step starts and ends ([SelfTestHost.saveReport]), with `STATUS: running step N/M url` at the
 * top until the run ends, so a run that is killed leaves a report that says where ([SelfTestReport.unfinished]).
 */
class SelfTestRunner(
    private val plan: SelfTestPlan,
    private val host: SelfTestHost,
    private val buildCommit: String? = null,
    private val meta: List<String> = emptyList(),
    private val onStatus: (String) -> Unit = {},
    private val onFinished: (SelfTestOutcome) -> Unit = {},
    private val loadTimeoutMs: Long = 60_000L,
) {
    private enum class Phase { IDLE, LOADING, WAITING, DONE }
    private val steps = plan.steps
    private val lock = Any()
    private var phase = Phase.IDLE
    private val results = ArrayList<SelfTestStepResult>()
    private var cur: SelfTestStepResult? = null
    private var timeline: SelfTestTimeline.Result? = null
    private var nextEvent = 0
    private var urlBeforeTap: String? = null
    private var hidden = false
    private var stepStart = 0L
    private var waitStart = 0L
    private var startedWall = 0L
    private var maxHeapMb = 0L
    private val log = ArrayList<String>()
    private var logDropped = 0
    private var stopped: SelfTestStop? = null
    private var lastStatus = ""

    val running: Boolean get() = synchronized(lock) { phase == Phase.LOADING || phase == Phase.WAITING }

    fun start() {
        synchronized(lock) {
            if (phase != Phase.IDLE) return
            startedWall = host.wallClockMs()
            startStep(0)
        }
        tick()
    }

    /** Advance the script by whatever time has passed. */
    fun tick() {
        val outcome = synchronized(lock) { tickLocked() }
        if (outcome != null) onFinished(outcome)
    }

    fun stop(reason: SelfTestStop) {
        val outcome = synchronized(lock) {
            if (phase != Phase.LOADING && phase != Phase.WAITING) null
            else {
                val c = cur!!; val now = host.uptimeMs()
                if (phase == Phase.LOADING) c.loadMs = now - stepStart else c.waitedMs = now - waitStart
                sampleHeap(c)
                showAgain(c)
                stopped = reason
                phase = Phase.DONE
                finishLocked()
            }
        }
        if (outcome != null) onFinished(outcome)
    }

    fun onLoadFinished() { synchronized(lock) { if (phase == Phase.LOADING) endLoad(LoadOutcome.LOADED, null) } }
    fun onLoadFailed(error: String) { synchronized(lock) { if (phase == Phase.LOADING) endLoad(LoadOutcome.FAILED, error) } }

    /** The engine ran out of memory: noted for the step, and the run goes on with the next one. */
    fun onOutOfMemory(where: String) {
        synchronized(lock) {
            val c = cur ?: return
            if (phase == Phase.DONE) return
            c.oomCount++
            c.oomNotes.add("out of memory reported by the engine: $where")
        }
    }

    fun onLogLine(line: String) {
        synchronized(lock) {
            if (phase == Phase.DONE || phase == Phase.IDLE) return
            if (log.size < MAX_LOG_LINES) log.add(line) else logDropped++
            val c = cur ?: return
            c.countErrors(line)
            // The guard can collect and release caches between two ticks.
            if ("memory: heap " in line) GUARD_HEAP.find(line)?.groupValues?.get(1)?.toLongOrNull()?.let { observeHeap(c, it) }
            if (c.lines.size < MAX_STEP_LINES) c.lines.add(line) else c.linesDropped++
        }
    }

    /** The report as it stands. */
    fun reportText(): String = synchronized(lock) { buildReport() }

    // ------------------------------------------------------------------ everything below runs with the lock held

    private fun tickLocked(): SelfTestOutcome? {
        val c = cur ?: return null
        val now = host.uptimeMs()
        if (phase == Phase.DONE) return null
        observeHeap(c, host.heapUsedMb())
        if (phase == Phase.LOADING && now - stepStart >= loadTimeoutMs) endLoad(LoadOutcome.TIMED_OUT, null)
        if (phase == Phase.WAITING) {
            val tl = timeline!!
            val elapsed = now - waitStart
            while (nextEvent < tl.events.size && elapsed >= tl.events[nextEvent].atMs) runEvent(c, tl.events[nextEvent++])
            if (elapsed >= tl.endMs && nextEvent >= tl.events.size) return completeStep(c)
        }
        if (phase == Phase.LOADING || phase == Phase.WAITING) publishStatus(c, now)
        return null
    }

    private fun startStep(i: Int) {
        val step = steps[i]
        val c = SelfTestStepResult(i + 1, step, host.wallClockMs())
        cur = c; results.add(c)
        urlBeforeTap = null
        phase = Phase.LOADING; stepStart = host.uptimeMs(); timeline = null; nextEvent = 0
        host.saveReport(buildReport())   // before the load: a crash in it leaves the step named
        try { if (step.referrer != null) host.startLoadFrom(step.url, step.referrer) else host.startLoad(step.url) } catch (e: Throwable) { endLoad(LoadOutcome.FAILED, "could not start the load: $e") }
    }

    private fun endLoad(outcome: LoadOutcome, error: String?) {
        val c = cur ?: return
        val now = host.uptimeMs()
        c.load = outcome; c.loadError = error; c.loadMs = now - stepStart
        phase = Phase.WAITING; waitStart = now; nextEvent = 0
        timeline = SelfTestTimeline.of(c.step)
    }

    private fun runEvent(c: SelfTestStepResult, e: SelfTestTimeline.Event) {
        when (e.kind) {
            SelfTestTimeline.Kind.SHOT -> takeShot(c, e.atMs)
            SelfTestTimeline.Kind.SHOW -> { c.actions.add("+${SelfTestTimeline.fmt(e.atMs)} s hide-and-show: ${safe { hidden = false; host.setHidden(false) }}") }
            SelfTestTimeline.Kind.ACTION -> {
                val a = e.action!!
                val note = safe { perform(a) }
                c.actions.add("+${SelfTestTimeline.fmt(e.atMs)} s ${a.kind}: $note")
            }
        }
    }

    private fun safe(f: () -> String): String = try { f() } catch (t: Throwable) { "failed: $t" }

    private fun perform(a: SelfTestAction): String = when (a.kind) {
        "reload" -> host.reload()
        "back" -> {
            val before = urlBeforeTap
            urlBeforeTap = null
            if (a.params["onlyIfNavigated"] != true) host.back()
            else {
                val now = host.currentUrl()
                if (before.isNullOrEmpty() || now.isNullOrEmpty() || before == now) "skipped: no URL change confirmed after tap"
                else host.back()
            }
        }
        "hide-and-show" -> { hidden = true; host.setHidden(true) + " (shown again after ${SelfTestTimeline.fmt(SelfTestTimeline.ms(a.num("seconds") ?: 5.0))} s)" }
        "scroll" -> {
            val f = a.num("fraction"); val px = a.num("px")
            if (f != null) host.scrollToFraction(f) else if (px != null) host.scrollBy(px.toInt()) else "skipped: scroll needs \"px\" or \"to\": \"bottom\""
        }
        "tap-selector", "tap-media-play" -> {
            val sel = a.selectors()
            urlBeforeTap = null
            if (sel.isEmpty()) "skipped: ${a.kind} needs a \"selector\""
            else {
                val before = host.currentUrl()
                val note = if (a.kind == "tap-media-play") host.tapMediaPlay(sel)
                else host.tapSelectorAt(sel, a.num("fx") ?: 0.5, a.num("fy") ?: 0.5)
                urlBeforeTap = before
                note
            }
        }
        "type" -> { val sel = a.selectors(); val text = a.str("text"); if (sel.isEmpty() || text == null) "skipped: type needs a \"selector\" and a \"text\"" else host.typeText(sel, text) }
        "key" -> host.pressKey(a.str("key") ?: "Enter")
        "wait" -> "waiting ${SelfTestTimeline.fmt(SelfTestTimeline.ms(a.num("seconds") ?: 1.0))} s"
        "stop-scripts-check" -> host.scriptsLive()
        else -> "skipped: unknown action '${a.kind}'"
    }

    private fun showAgain(c: SelfTestStepResult) {
        if (!hidden) return
        hidden = false
        c.actions.add("(the run ended while hidden: shown again) ${safe { host.setHidden(false) }}")
    }

    private fun takeShot(c: SelfTestStepResult, atMs: Long) {
        val name = "%02d-%s-t%s.jpg".format(c.index, slug(c.step.label), SelfTestTimeline.fmt(atMs))
        val ok = try { host.screenshot(name) } catch (e: Throwable) { false }
        c.shots.add(if (ok) name else "$name (could not be taken)")
        observeHeap(c, host.heapUsedMb())
    }

    private fun observeHeap(c: SelfTestStepResult, used: Long) {
        c.peakHeapMb = maxOf(c.peakHeapMb, used)
        maxHeapMb = maxOf(maxHeapMb, used)
    }

    private fun sampleHeap(c: SelfTestStepResult) {
        c.heapUsedMb = host.heapUsedMb(); c.heapMaxMb = host.heapMaxMb()
        observeHeap(c, c.heapUsedMb)
    }

    private fun completeStep(c: SelfTestStepResult): SelfTestOutcome? {
        c.waitedMs = timeline!!.endMs
        sampleHeap(c)
        showAgain(c)
        safe { host.pageSummary() }.takeIf { it.isNotEmpty() }?.let { c.actions.add("final page: $it") }
        c.viewportDiagnostics = safe { host.viewportDiagnostics() }
        c.memoryDiagnostics = try { host.stepMemoryDiagnostics(c.index) } catch (e: Throwable) { "unavailable" }
        c.completed = true
        if (c.index < steps.size) { startStep(c.index); return null }
        phase = Phase.DONE
        return finishLocked()
    }

    private fun finishLocked(): SelfTestOutcome {
        val text = buildReport()
        host.saveReport(text)
        val c = cur
        return SelfTestOutcome(stopped == null, if (stopped != null && c != null) c.index else 0, stopped, results.count { it.load == LoadOutcome.LOADED },
            steps.size, results.sumOf { it.scriptErrors }, maxHeapMb, text)
    }

    private fun publishStatus(c: SelfTestStepResult, now: Long) {
        val head = "Self-test ${c.index}/${steps.size}: ${c.step.label}"
        val s = if (phase == Phase.LOADING) "$head, loading (${(now - stepStart) / 1000} s)"
        else "$head, ${maxOf(0L, (timeline!!.endMs - (now - waitStart) + 999) / 1000)} s left"
        if (s != lastStatus) { lastStatus = s; onStatus(s) }
    }

    private fun statusLine(): String = when {
        phase == Phase.DONE && stopped == null -> "STATUS: finished, ${results.count { it.load == LoadOutcome.LOADED }}/${steps.size} steps loaded"
        phase == Phase.DONE -> "STATUS: stopped at step ${cur?.index}/${steps.size} (${stopped!!.text})" +
            if (stopped == SelfTestStop.BACKGROUND) "\nNOTE: timers pause while the app is in the background, so the timings of the step in progress are not valid" else ""
        else -> "STATUS: running step ${cur?.index}/${steps.size} ${cur?.step?.url}"
    }

    private fun header(): List<String> {
        val h = ArrayList<String>()
        h.add("plan: ${plan.name}" + if (plan.version.isNotEmpty()) " (version ${plan.version})" else "")
        h.add("build commit: ${buildCommit ?: "unknown"}")
        if (plan.buildNote.isNotEmpty()) h.add("build note: ${plan.buildNote}")
        plan.fallbackReason?.let { h.add("PLAN PROBLEM: $it; the built-in baseline plan was used instead") }
        h.addAll(meta)
        return h
    }

    private fun buildReport(): String = SelfTestReport.build(statusLine(), startedWall, header(), steps, results, maxHeapMb, log, logDropped)

    companion object {
        private val GUARD_HEAP = Regex("""^(?:\d\d:\d\d:\d\d\.\d{3} )?(?:\[frame \d+ [^\]]+\] )*memory: heap (\d+)/\d+ MB\b""")
        const val MAX_LOG_LINES = 6000
        const val MAX_STEP_LINES = 1500
        fun slug(s: String) = s.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifEmpty { "page" }
    }
}

/** Builds and reads report.txt. */
object SelfTestReport {
    const val LOG_MARKER = "==== Full Diagnostics log of the run (oldest first) ===="
    private const val CRASH_MARKER = "==== Crash text ===="
    private val RUNNING = Regex("^STATUS: running step (\\d+)/(\\d+) (.*)$", RegexOption.MULTILINE)

    class Unfinished(val step: Int, val total: Int, val url: String)

    /** A report whose run never ended (the app was killed or crashed): where it was. Null for a finished or stopped one. */
    fun unfinished(text: String): Unfinished? =
        RUNNING.find(text.substringBefore(LOG_MARKER))?.let { Unfinished(it.groupValues[1].toInt(), it.groupValues[2].toInt(), it.groupValues[3]) }

    /** The plan, the summary table and the per-step lines: everything above the full log. */
    fun summaryOf(text: String): String = text.substringBefore(LOG_MARKER).trimEnd()

    /** A report of a run that was killed, as it is once the app has started again: the status says so and the crash text, if any, goes in. */
    fun markInterrupted(text: String, crash: String?): String {
        val u = unfinished(text) ?: return text
        var t = RUNNING.replace(text) { "STATUS: stopped at step ${u.step}/${u.total} (the app was closed or crashed; ${if (crash == null) "no crash text was found" else "crash text below"})" }
        val section = "$CRASH_MARKER\n${crash?.take(4000) ?: "(none)"}\n\n"
        t = if (t.contains(LOG_MARKER)) t.replaceFirst(LOG_MARKER, section + LOG_MARKER) else t + "\n" + section
        return t
    }

    fun build(status: String, startedWall: Long, header: List<String>, steps: List<SelfTestStep>, results: List<SelfTestStepResult>,
              maxHeapMb: Long, log: List<String>, logDropped: Int): String {
        val sb = StringBuilder()
        sb.append("Palladium self-test report\n").append(status).append('\n')
        sb.append("started: ").append(fmtDate(startedWall)).append('\n')
        for (m in header) sb.append(m).append('\n')
        sb.append("\nSUMMARY\n")
        val rows = ArrayList<List<String>>()
        rows.add(listOf("#", "step", "load", "total ms", "scripts ms", "JS err", "GCs", "heap MB end", "low MB", "flags", "incl. frame JS", "peak MB"))
        for (i in steps.indices) {
            val r = results.getOrNull(i)
            if (r == null) { rows.add(listOf("${i + 1}", steps[i].label, "not run", "-", "-", "-", "-", "-", "-", "-", "-", "-")); continue }
            val ll = r.loadLine; val ph = r.profileHeaders.firstOrNull()
            val gc = ph?.let { GCS.find(it) }
            rows.add(listOf("${i + 1}", steps[i].label, loadText(r), num(ll, TOTAL), num(ll, SCRIPTS), if (r.lines.isEmpty() && r.load == LoadOutcome.NOT_FINISHED) "-" else "${r.scriptErrors}",
                gc?.let { "${it.groupValues[1]}/${it.groupValues[2]}ms" } ?: "-", if (r.heapUsedMb >= 0) "${r.heapUsedMb}/${r.heapMaxMb}" else "-", num(ll, LOW), "${r.flagged.size}", "${r.frameErrors}", if (r.peakHeapMb >= 0) "${r.peakHeapMb}" else "-"))
        }
        val w = rows[0].indices.map { c -> rows.maxOf { it[c].length } }
        for (row in rows) sb.append(row.indices.joinToString("  ") { row[it].padEnd(w[it]) }.trimEnd()).append('\n')
        val loaded = results.count { it.load == LoadOutcome.LOADED }
        sb.append("${loaded}/${steps.size} steps loaded, ${results.sumOf { it.scriptErrors }} script errors, max heap used $maxHeapMb MB, ${results.sumOf { it.flagged.size }} flagged lines\n")
        sb.append("Script errors in frames (included above): ${results.sumOf { it.frameErrors }}\n")
        sb.append("\nSTEPS\n")
        for (i in steps.indices) {
            val s = steps[i]; val r = results.getOrNull(i)
            sb.append("\n--- step ${i + 1}/${steps.size}: ${s.label}${s.group?.let { " [$it]" } ?: ""}\nurl: ${s.url}\n")
            s.check?.let { sb.append("check: ").append(it).append('\n') }
            if (r == null) { sb.append("not run\n"); continue }
            sb.append("started: ${fmtDate(r.startedWallMs)}\n")
            sb.append("load: ${loadText(r)}${if (r.load == LoadOutcome.NOT_FINISHED) " (${r.loadMs} ms)" else " after ${r.loadMs} ms"}${r.loadError?.let { ": $it" } ?: ""}\n")
            if (r.completed) sb.append("waited: ${SelfTestTimeline.fmt(r.waitedMs)} s after the load\n")
            else if (r.load != LoadOutcome.NOT_FINISHED) sb.append("waited: ${SelfTestTimeline.fmt(r.waitedMs)} s, then the step was cut short\n")
            for (a in r.actions) sb.append("action: ").append(a).append('\n')
            if (r.viewportDiagnostics.isNotEmpty()) sb.append("viewport: ").append(r.viewportDiagnostics).append('\n')
            if (r.heapUsedMb >= 0) sb.append("java heap at the end of the wait: used ${r.heapUsedMb} of max ${r.heapMaxMb} MB\n")
            if (r.peakHeapMb >= 0) sb.append("highest observed java heap: ${r.peakHeapMb} MB\n")
            if (r.memoryDiagnostics.isNotEmpty()) sb.append("memory diagnostics: ").append(r.memoryDiagnostics).append('\n')
            sb.append("script errors: ${r.scriptErrors} (including ${r.frameErrors} in frames)\n")
            if (r.oomCount > 0) sb.append("out-of-memory reports from the engine: ${r.oomCount}\n")
            if (r.shots.isNotEmpty()) sb.append("screenshots: ${r.shots.joinToString(", ")}\n")
            if (!r.completed) sb.append("(this step did not complete)\n")
            val fl = r.flagged
            if (fl.isNotEmpty()) {
                sb.append("flagged lines (${fl.size}):\n")
                for (l in fl.take(20)) sb.append("  ").append(l.take(400).replace('\n', ' ')).append('\n')
                if (fl.size > 20) sb.append("  (${fl.size - 20} more: see the full log)\n")
            }
            for (l in r.tapLines.take(10)) sb.append(l.take(400).replace('\n', ' ')).append('\n')
            r.loadLine?.let { sb.append(it).append('\n') }
            for (l in r.profileHeaders) sb.append(l).append('\n')
            if (r.linesDropped > 0) sb.append("(${r.linesDropped} more log lines of this step are only counted)\n")
        }
        sb.append('\n').append(LOG_MARKER).append('\n')
        if (logDropped > 0) sb.append("($logDropped lines after the first ${log.size} left out)\n")
        for (l in log) sb.append(l).append('\n')
        return sb.toString()
    }

    private val TOTAL = Regex("total (\\d+) ms")
    private val SCRIPTS = Regex("scripts (\\d+) ms")
    private val LOW = Regex("low (\\d+) MB")
    private val GCS = Regex("(\\d+) GCs (\\d+) ms")
    private fun num(line: String?, re: Regex) = line?.let { re.find(it)?.groupValues?.get(1) } ?: "-"
    private fun loadText(r: SelfTestStepResult) = when (r.load) {
        LoadOutcome.LOADED -> "loaded"; LoadOutcome.TIMED_OUT -> "timed out"; LoadOutcome.FAILED -> "failed"; LoadOutcome.NOT_FINISHED -> "not finished"
    }
    private fun fmtDate(ms: Long) = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date(ms))
}
