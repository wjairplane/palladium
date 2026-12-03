package app.palladium.engine.selftest

/** Something done to the page during a step's wait, [atSec] seconds after its load ended; [shotAfterSec] adds a screenshot that long after the action is over. */
class SelfTestAction(val atSec: Double, val kind: String, val params: Map<String, Any?> = emptyMap(), val shotAfterSec: Double? = null) {
    fun num(key: String): Double? = (params[key] as? Double)
    fun str(key: String): String? = params[key] as? String
    /** `selector` or `selectors`: one text or a list, tried in order. */
    fun selectors(): List<String> = (params["selectors"] as? List<*>)?.filterIsInstance<String>().orEmpty() + listOfNotNull(str("selector"))
}

/**
 * One page of the self-test: load [url] in the tab, wait [waitSec] seconds after the load ends, doing [actions] and taking screenshots
 * [shotsAtSec] seconds after the load ended. [check] is what to look at in the screenshots (shown in the report); [group] says
 * whether the step is part of the baseline or targeted at this build's changes.
 */
class SelfTestStep(
    val label: String, val url: String, val waitSec: Double, val shotsAtSec: List<Double> = listOf(waitSec),
    val actions: List<SelfTestAction> = emptyList(), val check: String? = null, val group: String? = null,
    /** Sent as the Referer of the step's load (a step that needs to look embedded in another page). */
    val referrer: String? = null,
)

class SelfTestPlan(val name: String, val version: String, val buildNote: String, val steps: List<SelfTestStep>, val fallbackReason: String? = null) {
    /**
     * The same plan for a slow device: every wait, screenshot time, action time and `seconds` is multiplied by [factor]
     * (the emulator). A factor of 1 returns the plan itself.
     */
    fun scaled(factor: Double): SelfTestPlan {
        if (factor == 1.0) return this
        fun k(a: SelfTestAction): SelfTestAction {
            val params = a.params.mapValues { (key, v) -> if ((key == "seconds") && v is Double) v * factor else v }
            return SelfTestAction(a.atSec * factor, a.kind, params, a.shotAfterSec?.let { it * factor })
        }
        return SelfTestPlan(name, version, buildNote, steps.map { s ->
            SelfTestStep(s.label, s.url, s.waitSec * factor, s.shotsAtSec.map { it * factor }, s.actions.map(::k), s.check, s.group, s.referrer)
        }, fallbackReason)
    }

    /** A rough length: the waits (and what the actions add to them) plus about 10 s for each load. */
    val estimatedMinutes: Int get() = Math.ceil((steps.sumOf { SelfTestTimeline.of(it).endMs + 10_000L }) / 60_000.0).toInt()

    companion object {
        /** The short fixed baseline: used when the plan file is missing or malformed (the report says so). */
        fun baseline(reason: String? = null) = SelfTestPlan("Baseline", "built-in", "Built-in baseline: Wikipedia, BBC, timeanddate.", listOf(
            SelfTestStep("Wikipedia: Cat", "https://en.wikipedia.org/wiki/Cat", 10.0, group = "baseline"),
            SelfTestStep("BBC News", "https://www.bbc.com/news", 15.0, group = "baseline"),
            SelfTestStep("timeanddate: World Clock", "https://www.timeanddate.com/worldclock/", 10.0, group = "baseline"),
        ), reason)

        /** Reads a plan; text that is not a usable plan gives the baseline with [fallbackReason] set. */
        fun parse(text: String?): SelfTestPlan {
            if (text == null) return baseline("the plan file is missing")
            return try { read(MiniJson.parse(text)) } catch (e: IllegalArgumentException) { baseline("the plan is malformed: ${e.message}") }
        }

        private fun read(root: Any?): SelfTestPlan {
            val o = root as? Map<*, *> ?: throw IllegalArgumentException("the top level is not an object")
            val rawSteps = o["steps"] as? List<*> ?: throw IllegalArgumentException("no \"steps\" list")
            if (rawSteps.isEmpty()) throw IllegalArgumentException("\"steps\" is empty")
            val steps = rawSteps.mapIndexed { i, s -> step(i + 1, s) }
            return SelfTestPlan((o["name"] as? String)?.ifBlank { null } ?: "unnamed plan", (o["version"] as? String) ?: "", (o["buildNote"] as? String) ?: "", steps)
        }

        private fun step(n: Int, s: Any?): SelfTestStep {
            val o = s as? Map<*, *> ?: throw IllegalArgumentException("step $n is not an object")
            val url = o["url"] as? String ?: throw IllegalArgumentException("step $n has no url")
            if (!(url.startsWith("http://") || url.startsWith("https://") || url.startsWith("about:"))) throw IllegalArgumentException("step $n: unsupported url '$url'")
            val wait = (o["wait"] as? Double) ?: 10.0
            if (wait < 0 || wait > 900) throw IllegalArgumentException("step $n: wait must be between 0 and 900 seconds")
            val shots = if (o.containsKey("shots")) (o["shots"] as? List<*> ?: throw IllegalArgumentException("step $n: shots is not a list")).map { it as? Double ?: throw IllegalArgumentException("step $n: a screenshot time is not a number") } else listOf(wait)
            val actions = (o["actions"] as? List<*>).orEmpty().mapNotNull { a ->
                val ao = a as? Map<*, *> ?: return@mapNotNull SelfTestAction(0.0, "(not an object)")
                SelfTestAction((ao["at"] as? Double) ?: 0.0, (ao["do"] as? String) ?: "(missing)", ao.entries.associate { (k, v) -> k.toString() to v }, ao["shot"] as? Double)
            }
            return SelfTestStep((o["label"] as? String) ?: url, url, wait, shots, actions, o["check"] as? String, o["group"] as? String, o["referrer"] as? String)
        }
    }
}

/** When things happen after a step's load has ended: screenshots, actions (hide-and-show and a stepped scroll become several events), and when the step is over. */
object SelfTestTimeline {
    enum class Kind { SHOW, SHOT, ACTION }
    class Event(val atMs: Long, val kind: Kind, val action: SelfTestAction? = null)
    class Result(val events: List<Event>, val endMs: Long)

    fun ms(sec: Double) = Math.round(sec * 1000.0)

    fun of(step: SelfTestStep): Result {
        val ev = ArrayList<Event>()
        val shots = LinkedHashSet<Long>()
        for (s in step.shotsAtSec) shots.add(ms(s))
        var end = ms(step.waitSec)
        for (a in step.actions) {
            val at = ms(a.atSec)
            var over = at
            when {
                a.kind == "hide-and-show" -> { over = at + ms(a.num("seconds") ?: 5.0); ev.add(Event(at, Kind.ACTION, a)); ev.add(Event(over, Kind.SHOW, a)) }
                a.kind == "scroll" && a.str("to") == "bottom" -> {
                    val n = (a.num("steps") ?: 5.0).toInt().coerceIn(1, 50); val every = ms(a.num("every") ?: 1.0)
                    for (k in 1..n) { over = at + (k - 1) * every; ev.add(Event(over, Kind.ACTION, SelfTestAction(a.atSec, "scroll", mapOf("fraction" to k.toDouble() / n)))) }
                }
                a.kind == "wait" -> { over = at + ms(a.num("seconds") ?: 1.0); ev.add(Event(at, Kind.ACTION, a)) }
                else -> ev.add(Event(at, Kind.ACTION, a))
            }
            a.shotAfterSec?.let { shots.add(over + ms(it)); over += ms(it) }
            if (over > end) end = over
        }
        for (t in shots) ev.add(Event(t, Kind.SHOT))
        // at one moment: the page is shown again, then looked at, then acted on
        ev.sortWith(compareBy<Event>({ it.atMs }, { it.kind.ordinal }))
        return Result(ev, end)
    }

    /** "60", "42.5": for file names and the report. */
    fun fmt(ms: Long): String = if (ms % 1000 == 0L) (ms / 1000).toString() else "%.1f".format(java.util.Locale.US, ms / 1000.0)
}
