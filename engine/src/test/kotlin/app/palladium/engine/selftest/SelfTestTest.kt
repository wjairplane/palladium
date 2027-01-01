package app.palladium.engine.selftest

import app.palladium.engine.css.CssParser
import app.palladium.engine.layout.Pipeline
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FakeHost : SelfTestHost {
    var now = 1_000L
    val calls = ArrayList<String>()
    val reports = ArrayList<String>()
    val shots = ArrayList<String>()
    var failShots = false
    var heap = 100L
    var url: String? = null
    override fun currentUrl(): String? = url
    var failTap = false
    override fun uptimeMs() = now
    override fun wallClockMs() = 1_700_000_000_000L + now
    override fun startLoad(url: String) { calls.add("load $url@$now") }
    override fun screenshot(fileName: String): Boolean { shots.add("$fileName@$now"); return !failShots }
    override fun heapUsedMb() = heap
    override fun heapMaxMb() = 512L
    override fun saveReport(text: String) { reports.add(text) }
    override fun reload(): String { calls.add("reload@$now"); return "reloading" }
    override fun back(): String { calls.add("back@$now"); return "went back" }
    override fun setHidden(hidden: Boolean): String { calls.add("hidden=$hidden@$now"); return if (hidden) "hidden" else "shown" }
    override fun scrollBy(px: Int): String { calls.add("scrollBy $px@$now"); return "scrolled $px" }
    override fun scrollToFraction(fraction: Double): String { calls.add("scrollTo %.2f@$now".format(java.util.Locale.US, fraction)); return "scrolled to $fraction" }
    override fun tapSelector(selectors: List<String>): String { calls.add("tap $selectors@$now"); if (failTap) error("boom"); return "tapped ${selectors.first()}" }
    override fun tapMediaPlay(selectors: List<String>): String { calls.add("play $selectors@$now"); return "hit Play" }
    override fun typeText(selectors: List<String>, text: String): String { calls.add("type $selectors=$text@$now"); return "typed $text" }
    override fun pressKey(key: String): String { calls.add("key $key@$now"); return "pressed $key" }
    override fun scriptsLive(): String { calls.add("live@$now"); return "scripts live: yes" }
}

class Driver(val plan: SelfTestPlan, loadTimeoutMs: Long = 60_000L) {
    val host = FakeHost()
    val finished = ArrayList<SelfTestOutcome>()
    val status = ArrayList<String>()
    val runner = SelfTestRunner(plan, host, "abc1234", listOf("desktop mode: off"), { status.add(it) }, { finished.add(it) }, loadTimeoutMs)
    fun advance(ms: Long) { var left = ms; while (left > 0) { val d = minOf(250L, left); host.now += d; left -= d; runner.tick() } }
}

fun plan(vararg steps: SelfTestStep) = SelfTestPlan("Test plan", "v1", "note about the build", steps.toList())
fun step(label: String, wait: Double, shots: List<Double> = listOf(wait), actions: List<SelfTestAction> = emptyList(), check: String? = null) =
    SelfTestStep(label, "https://example.com/${label.lowercase().replace(' ', '-')}", wait, shots, actions, check)

class SelfTestRunnerTest {
    @Test fun stepsRunInOrderAndTheWaitCountsFromTheLoadEnd() {
        val d = Driver(plan(step("One", 10.0), step("Two", 5.0), step("Three", 5.0)))
        d.runner.start()
        assertEquals(listOf("load https://example.com/one@1000"), d.host.calls)
        d.advance(1000); d.runner.onLoadFinished()          // load ended at 2000
        d.advance(9750); assertEquals(1, d.host.calls.size)  // 11 750: not yet
        d.advance(250)                                       // 12 000: the wait is over
        assertEquals("load https://example.com/two@12000", d.host.calls[1])
        d.runner.onLoadFinished(); d.advance(5000)
        assertEquals("load https://example.com/three@17000", d.host.calls[2])
        d.runner.onLoadFinished(); d.advance(5000)
        assertEquals(1, d.finished.size)
        val o = d.finished[0]
        assertTrue(o.finished); assertEquals(3, o.stepsLoaded); assertEquals(3, o.totalSteps)
        assertEquals("Self-test finished: 3/3 steps loaded, 0 errors, max heap 100 MB", o.headline)
        assertEquals(listOf("01-one-t10.jpg@12000", "02-two-t5.jpg@17000", "03-three-t5.jpg@22000"), d.host.shots)
        d.advance(10_000); assertEquals(1, d.finished.size); assertEquals(3, d.host.calls.size)
    }

    @Test fun aLoadThatNeverFinishesTimesOutAndTheWaitStartsThen() {
        val d = Driver(plan(step("Slow", 4.0), step("Next", 1.0)))
        d.runner.start()
        d.advance(59_750); assertEquals(1, d.host.calls.size)
        d.advance(250)   // 60 s of loading
        assertTrue(d.runner.reportText().contains("timed out"))
        d.advance(3750); assertEquals(1, d.host.calls.size)
        d.advance(250); assertEquals(2, d.host.calls.size)
        assertTrue(d.host.calls[1].endsWith("@65000"))
    }

    @Test fun aFailedLoadIsRecordedAndTheRunContinues() {
        val d = Driver(plan(step("Bad", 1.0), step("Good", 1.0)))
        d.runner.start(); d.advance(500)
        d.runner.onLoadFailed("Not enough memory to load this page")
        d.advance(1000)
        assertEquals(2, d.host.calls.size)
        d.runner.onLoadFinished(); d.advance(1000)
        val o = d.finished.single()
        assertEquals(1, o.stepsLoaded)
        assertTrue(o.report.contains("failed after") && o.report.contains("Not enough memory"))
    }

    @Test fun stopMidStepEndsCleanlyAndReportsWhatWasDone() {
        val d = Driver(plan(step("One", 5.0), step("Two", 20.0), step("Three", 5.0)))
        d.runner.start(); d.runner.onLoadFinished(); d.advance(5000)
        d.runner.onLoadFinished(); d.advance(7000)
        d.runner.stop(SelfTestStop.USER)
        val o = d.finished.single()
        assertFalse(o.finished); assertEquals(2, o.stoppedAtStep)
        assertTrue(o.report.contains("STATUS: stopped at step 2/3 (Stop was pressed)"))
        assertTrue(o.report.contains("waited: 7 s, then the step was cut short"))
        assertTrue(o.report.contains("--- step 3/3: Three") && o.report.contains("not run"))
        d.advance(60_000); d.runner.stop(SelfTestStop.BACK)
        assertEquals(1, d.finished.size); assertEquals(2, d.host.calls.size)
        assertNull(SelfTestReport.unfinished(o.report))
    }

    @Test fun stopDuringTheLoadAndBackgroundNote() {
        val d = Driver(plan(step("One", 5.0)))
        d.runner.start(); d.advance(2000)
        d.runner.stop(SelfTestStop.BACKGROUND)
        val o = d.finished.single()
        assertTrue(o.report.contains("the app went to the background"))
        assertTrue(o.report.contains("timings of the step in progress are not valid"))
        assertTrue(o.report.contains("load: not finished"))
    }

    @Test fun errorTotalsIncludeLateAndNestedFrameErrorsOnce() {
        val d = Driver(plan(step("One", 1.0), step("Two", 1.0)))
        d.runner.start()
        val frame = "[frame 1 example.org] "
        d.runner.onLogLine("js error: top")
        d.runner.onLogLine("scripts: 1 found, 1 run, 1 error")
        d.runner.onLogLine("${frame}js error: child")
        d.runner.onLogLine("${frame}scripts: 1 found, 1 run, 1 error")
        d.runner.onLoadFinished()
        d.runner.onLogLine("12:00:00.100 ${frame}[frame 2 null] js error: late")
        d.runner.onLogLine("${frame}console: js error: misleading text")
        d.advance(1000)
        d.runner.onLoadFinished()
        repeat(SelfTestRunner.MAX_STEP_LINES) { d.runner.onLogLine("console: busy") }
        d.runner.onLogLine("${frame}js unhandled rejection: late")
        d.advance(1000)
        val outcome = d.finished.single()
        assertEquals(4, outcome.scriptErrors)
        val summary = SelfTestReport.summaryOf(outcome.report)
        assertTrue(summary.contains("Script errors in frames (included above): 3"))
        assertTrue(summary.contains("script errors: 3 (including 2 in frames)"))
        assertTrue(summary.contains("script errors: 1 (including 1 in frames)"))
        assertTrue(summary.contains("[frame 2 null] js error: late"))
    }

    @Test fun cappedErrorsAreNotRepeatedAtStopOrLostOnReload() {
        val d = Driver(plan(step("One", 1.0)))
        d.runner.start()
        d.runner.onLogLine("js error: first")
        d.runner.onLogLine("scripts: 2 found, 2 run, 3 errors (2 not shown)")
        d.runner.onLogLine("scripts: stopped (navigating away), 3 more errors not shown")
        d.runner.onLogLine("scripts: 1 found, 1 run, 1 error")
        d.runner.onLoadFinished()
        d.advance(1000)
        assertEquals(5, d.finished.single().scriptErrors)
    }

    @Test fun conditionalBackRequiresAChangedUrlAfterATapInThisStep() {
        val tap = SelfTestAction(0.25, "tap-selector", mapOf("selector" to "a"))
        val back = SelfTestAction(0.75, "back", mapOf("onlyIfNavigated" to true))
        val d = Driver(plan(step("Same", 1.0, actions = listOf(tap, back)),
            step("Changed", 1.0, actions = listOf(tap, back, SelfTestAction(1.0, "tap-selector", tap.params))),
            step("No tap", 1.0, actions = listOf(back))))
        d.runner.start()
        d.host.url = "https://example.org/redirected"
        d.runner.onLoadFinished()
        d.advance(1000)
        assertFalse(d.host.calls.any { it.startsWith("back@") })
        d.runner.onLoadFinished()
        d.advance(250)
        d.host.url = "https://example.org/result"
        d.advance(750)
        assertEquals(1, d.host.calls.count { it.startsWith("back@") })
        d.host.url = "https://example.org/new-step"
        d.runner.onLoadFinished()
        d.advance(1000)
        assertEquals(1, d.host.calls.count { it.startsWith("back@") })
        assertTrue(d.finished.single().report.contains("skipped: no URL change confirmed after tap"))
    }

    @Test fun peakIncludesGuardAndTicksWhileEndHeapIsSeparate() {
        val d = Driver(plan(step("NYT", 1.0), step("BBC", 1.0)))
        d.runner.start()
        d.runner.onLoadFinished()
        repeat(SelfTestRunner.MAX_STEP_LINES) { d.runner.onLogLine("console: busy") }
        d.runner.onLogLine("22:18:40.083 memory: heap 492/512 MB (heap over 80%), caches dropped, now heap 273/512 MB")
        d.host.heap = 398
        d.advance(1000)
        d.host.heap = 410
        d.advance(250)
        d.runner.onLoadFinished()
        d.runner.onLogLine("console: memory: heap 500/512 MB")
        d.host.heap = 233
        d.advance(1000)
        val result = d.finished.single()
        assertEquals(492L, result.maxHeapMb)
        assertTrue(result.report.contains("peak MB"))
        assertTrue(result.report.contains("used 398 of max 512 MB\nhighest observed java heap: 492 MB"))
        assertTrue(result.report.contains("used 233 of max 512 MB\nhighest observed java heap: 410 MB"))
    }

    @Test fun reportHasTheNumbersTheLinesAndTheHeader() {
        val d = Driver(plan(step("One", 2.0, check = "The photo must be visible")))
        d.runner.start()
        d.runner.onLogLine("12:00:00.100 scripts: 5 found, 5 run, 3 errors, 0 timers pending")
        d.runner.onLogLine("12:00:00.200 load: net 100 ms, parse 50 ms, styles 20 ms, scripts 400 ms (0 forced layouts 0 ms, 0 ms waiting for script downloads), images 0 ms, layout 80 ms, total 900 ms, heap 193/512 MB, low 150 MB since the last load, url https://example.com/one")
        d.runner.onLogLine("12:00:00.300 profile: load of 900 ms, 40 samples every 5 ms; debuggable build, 8 cores, heap 193/512 MB, 12 GCs 340 ms (30% of it), load #4 of this process, cpu probe 20 ms before and 22 ms after, power save off, thermal status 0")
        d.runner.onLogLine("12:00:00.400 memory: heap 480/512 MB, caches dropped, now 400/512 MB")
        d.runner.onLogLine("12:00:00.500 js: timer: script ran too long [2530 ms]")
        d.runner.onLogLine("12:00:00.600 js: timer: paused while the page is hidden")
        d.runner.onLogLine("12:00:00.700 watchdog: UI thread has not responded for 2100 ms")
        d.runner.onLogLine("12:00:00.800 tap: (10,20) → <button> | handlers: ran | default: none")
        d.runner.onOutOfMemory("thread palladium-js")
        d.runner.onLoadFinished(); d.advance(2000)
        val r = d.finished.single().report
        assertTrue(r.startsWith("Palladium self-test report\nSTATUS: finished, 1/1 steps loaded\n"))
        assertTrue(r.contains("plan: Test plan (version v1)") && r.contains("build commit: abc1234") && r.contains("build note: note about the build"))
        assertTrue(r.contains("desktop mode: off"))
        val table = r.lines().first { it.startsWith("1  One") }
        assertTrue(Regex("1\\s+One\\s+loaded\\s+900\\s+400\\s+3\\s+12/340ms\\s+100/512\\s+150\\s+5").containsMatchIn(table), table)
        assertTrue(r.contains("1/1 steps loaded, 3 script errors, max heap used 480 MB, 5 flagged lines"))
        assertTrue(r.contains("check: The photo must be visible"))
        assertTrue(r.contains("java heap at the end of the wait: used 100 of max 512 MB"))
        assertTrue(r.contains("out-of-memory reports from the engine: 1"))
        assertTrue(r.contains("12:00:00.800 tap: (10,20)"))
        assertTrue(r.indexOf("watchdog: UI thread") < r.indexOf(SelfTestReport.LOG_MARKER))
        val summary = SelfTestReport.summaryOf(r)
        assertFalse(summary.contains(SelfTestReport.LOG_MARKER)); assertFalse(summary.contains("12:00:00.800 tap: (10,20) → <button> | handlers: ran | default: none\n12:00:00.100"))
        assertTrue(r.substringAfter(SelfTestReport.LOG_MARKER).contains("12:00:00.100 scripts: 5 found"))
    }

    @Test fun urlsInTheLoadLineAreNotFlagged() {
        assertFalse(SelfTestStepResult.isFlagged("load: total 10 ms, url https://example.com/crash-course"))
        assertTrue(SelfTestStepResult.isFlagged("js: Out of memory in a script"))
    }

    @Test fun reportIsWrittenAfterEveryStepAndNamesTheStepInProgress() {
        val d = Driver(plan(step("One", 1.0), step("Two", 1.0)))
        d.runner.start()
        assertEquals(1, d.host.reports.size)
        assertEquals(1, SelfTestReport.unfinished(d.host.reports.last())!!.step)
        d.runner.onLoadFinished(); d.advance(1000)
        val u = SelfTestReport.unfinished(d.host.reports.last())!!
        assertEquals(2, u.step); assertEquals(2, u.total); assertEquals("https://example.com/two", u.url)
        assertTrue(d.host.reports.last().contains("waited: 1 s after the load"))   // step 1 is already in it
        d.runner.onLoadFinished(); d.advance(1000)
        assertNull(SelfTestReport.unfinished(d.host.reports.last()))
        assertTrue(d.host.reports.last().contains("STATUS: finished"))
    }

    @Test fun markInterruptedAddsTheCrashTextAndStopsLookingUnfinished() {
        val d = Driver(plan(step("One", 1.0)))
        d.runner.start(); d.runner.onLogLine("12:00:00.000 something")
        val partial = d.host.reports.last()
        assertNotNull(SelfTestReport.unfinished(partial))
        val fixed = SelfTestReport.markInterrupted(d.runner.reportText(), "Java crash on thread 'x'\nOutOfMemoryError")
        assertNull(SelfTestReport.unfinished(fixed))
        assertTrue(fixed.contains("STATUS: stopped at step 1/1 (the app was closed or crashed; crash text below)"))
        assertTrue(SelfTestReport.summaryOf(fixed).contains("OutOfMemoryError"))
        assertTrue(SelfTestReport.markInterrupted(partial, null).contains("no crash text was found"))
    }

    @Test fun outOfMemoryIsRecordedAndTheRunContinues() {
        val d = Driver(plan(step("One", 2.0), step("Two", 1.0)))
        d.runner.start(); d.runner.onLoadFinished(); d.advance(500)
        d.runner.onOutOfMemory("the load"); d.runner.onLogLine("12:00:01.000 memory: out of memory in the load (500/512 MB): caches dropped, this page's scripts are stopped")
        d.advance(1500)
        assertEquals(2, d.host.calls.size)
        d.runner.onLoadFinished(); d.advance(1000)
        val o = d.finished.single()
        assertTrue(o.finished)
        assertTrue(o.report.contains("out of memory reported by the engine: the load"))
        assertTrue(o.report.contains("out-of-memory reports from the engine: 1"))
    }

    @Test fun aScreenshotThatFailsIsNotedAndNothingStops() {
        val d = Driver(plan(step("One", 1.0)))
        d.host.failShots = true
        d.runner.start(); d.runner.onLoadFinished(); d.advance(1000)
        assertTrue(d.finished.single().report.contains("01-one-t1.jpg (could not be taken)"))
    }

    @Test fun statusTextCountsDown() {
        val d = Driver(plan(step("BBC News", 15.0)))
        d.runner.start(); d.runner.onLoadFinished(); d.advance(3000)
        assertEquals("Self-test 1/1: BBC News, 12 s left", d.status.last())
    }

    @Test fun launchFailureOfALoadIsAFailedStep() {
        val d = Driver(plan(step("One", 1.0)))
        val h = object : SelfTestHost by d.host { override fun startLoad(url: String) = error("no tab") }
        val finished = ArrayList<SelfTestOutcome>()
        val r = SelfTestRunner(plan(step("One", 1.0)), h, null, emptyList(), {}, { finished.add(it) })
        r.start(); d.host.now += 1000; r.tick(); d.host.now += 1000; r.tick()
        assertEquals(1, finished.size)
        assertTrue(finished[0].report.contains("could not start the load"))
        assertTrue(finished[0].report.contains("build commit: unknown"))
    }
}

class SelfTestActionsTest {
    private fun run(vararg actions: SelfTestAction, wait: Double = 10.0, shots: List<Double> = emptyList()): Driver {
        val d = Driver(plan(step("Act", wait, shots, actions.toList())))
        d.runner.start(); d.runner.onLoadFinished(); d.advance((wait * 1000).toLong() + 20_000)
        return d
    }
    private fun act(at: Double, kind: String, vararg p: Pair<String, Any?>, shot: Double? = null) = SelfTestAction(at, kind, mapOf("do" to kind) + p, shot)

    @Test fun reloadAndBackRunAtTheirTime() {
        val d = run(act(2.0, "reload"), act(4.0, "back"))
        assertTrue(d.host.calls.contains("reload@3000")); assertTrue(d.host.calls.contains("back@5000"))
        val r = d.finished.single().report
        assertTrue(r.contains("action: +2 s reload: reloading") && r.contains("action: +4 s back: went back"))
    }

    @Test fun hideAndShowHidesThenShowsAfterTheSeconds() {
        val d = run(act(3.0, "hide-and-show", "seconds" to 5.0), wait = 10.0)
        assertEquals(listOf("hidden=true@4000", "hidden=false@9000"), d.host.calls.filter { it.startsWith("hidden") })
        assertTrue(d.finished.single().report.contains("action: +3 s hide-and-show: hidden"))
    }

    @Test fun hideAndShowDefaultsToFiveSecondsAndNeverLeavesThePageHiddenWhenStopped() {
        val d = Driver(plan(step("Act", 30.0, emptyList(), listOf(act(1.0, "hide-and-show")))))
        d.runner.start(); d.runner.onLoadFinished(); d.advance(2000)
        assertEquals(listOf("hidden=true@2000"), d.host.calls.filter { it.startsWith("hidden") })
        d.runner.stop(SelfTestStop.USER)
        assertEquals("hidden=false@3000", d.host.calls.last())
    }

    @Test fun stepIsLongerThanItsWaitWhenAnActionNeedsIt() {
        val d = Driver(plan(step("Act", 2.0, emptyList(), listOf(act(1.0, "hide-and-show", "seconds" to 6.0))), step("Next", 1.0)))
        d.runner.start(); d.runner.onLoadFinished(); d.advance(6000)
        assertEquals(1, d.host.calls.count { it.startsWith("load") })
        d.advance(1000)
        assertEquals(2, d.host.calls.count { it.startsWith("load") })
    }

    @Test fun scrollByPixelsAndToTheBottomInSteps() {
        val d = run(act(1.0, "scroll", "px" to 800.0), act(3.0, "scroll", "to" to "bottom", "steps" to 4.0, "every" to 2.0))
        assertTrue(d.host.calls.contains("scrollBy 800@2000"))
        assertEquals(listOf("scrollTo 0.25@4000", "scrollTo 0.50@6000", "scrollTo 0.75@8000", "scrollTo 1.00@10000"), d.host.calls.filter { it.startsWith("scrollTo") })
    }

    @Test fun scrollWithoutAnythingToDoIsSkipped() {
        val d = run(act(1.0, "scroll"))
        assertTrue(d.finished.single().report.contains("skipped: scroll needs"))
    }

    @Test fun tapSelectorTapsAndShootsAfterwards() {
        val d = run(act(2.0, "tap-selector", "selector" to "button.theme", shot = 2.0), act(6.0, "tap-selector", "selectors" to listOf("text=Learn", "button.menu"), shot = 1.0), wait = 10.0)
        assertTrue(d.host.calls.contains("tap [button.theme]@3000"))
        assertTrue(d.host.calls.contains("tap [text=Learn, button.menu]@7000"))
        assertEquals(listOf("01-act-t4.jpg@5000", "01-act-t7.jpg@8000"), d.host.shots)
        val r = d.finished.single().report
        assertTrue(r.contains("action: +2 s tap-selector: tapped button.theme"))
    }

    @Test fun tapMediaPlayUsesTheNativeControlAction() {
        val d = run(act(3.0, "tap-media-play", "selectors" to listOf("video[controls]"), shot = 1.0))
        assertTrue(d.host.calls.contains("play [video[controls]]@4000"))
        assertEquals(listOf("01-act-t4.jpg@5000"), d.host.shots)
        assertTrue(d.finished.single().report.contains("action: +3 s tap-media-play: hit Play"))
    }

    @Test fun tapSelectorWithoutSelectorIsSkippedAndAFailingTapIsNotFatal() {
        val d = Driver(plan(step("Act", 4.0, emptyList(), listOf(act(1.0, "tap-selector"), act(2.0, "tap-selector", "selector" to "x"))), step("Next", 1.0)))
        d.host.failTap = true
        d.runner.start(); d.runner.onLoadFinished(); d.advance(4000)
        assertEquals(2, d.host.calls.count { it.startsWith("load") })
        val r = d.runner.reportText()
        assertTrue(r.contains("skipped: tap-selector needs") && r.contains("tap-selector: failed: java.lang.IllegalStateException: boom"))
    }

    @Test fun waitAndStopScriptsCheck() {
        val d = run(act(1.0, "stop-scripts-check"), act(2.0, "wait", "seconds" to 12.0), wait = 5.0)
        assertTrue(d.host.calls.contains("live@2000"))
        val r = d.finished.single().report
        assertTrue(r.contains("scripts live: yes") && r.contains("waiting 12 s"))
        assertTrue(r.contains("waited: 14 s after the load"))   // the wait action pushed the end to 2 + 12 s
    }

    @Test fun unknownActionsAreSkippedNotFatal() {
        val d = Driver(plan(step("Act", 3.0, emptyList(), listOf(act(1.0, "juggle"), SelfTestAction(0.5, "(missing)")))))
        d.runner.start(); d.runner.onLoadFinished(); d.advance(3000)
        val o = d.finished.single()
        assertTrue(o.finished)
        assertTrue(o.report.contains("skipped: unknown action 'juggle'") && o.report.contains("skipped: unknown action '(missing)'"))
    }
}

class SelfTestPlanTest {
    private val good = """{
      "name": "Plan A", "version": "2026-11-18a", "buildNote": "check the pause fix",
      "steps": [
        {"label": "Cat", "url": "https://en.wikipedia.org/wiki/Cat", "wait": 10, "group": "baseline"},
        {"label": "NYT", "url": "https://www.nytimes.com/", "wait": 120, "shots": [0, 60, 120], "check": "carries on after the hide",
         "actions": [{"at": 40, "do": "hide-and-show", "seconds": 5}, {"at": 5, "do": "tap-selector", "selectors": ["a", "text=Learn"], "shot": 2}, {"do": "dance"}]}
      ]}"""

    @Test fun parsesAGoodPlan() {
        val p = SelfTestPlan.parse(good)
        assertNull(p.fallbackReason)
        assertEquals("Plan A", p.name); assertEquals("2026-11-18a", p.version); assertEquals("check the pause fix", p.buildNote)
        assertEquals(2, p.steps.size)
        assertEquals(listOf(10.0), p.steps[0].shotsAtSec); assertEquals("baseline", p.steps[0].group)
        val n = p.steps[1]
        assertEquals(listOf(0.0, 60.0, 120.0), n.shotsAtSec); assertEquals("carries on after the hide", n.check)
        assertEquals(listOf("hide-and-show", "tap-selector", "dance"), n.actions.map { it.kind })
        assertEquals(40.0, n.actions[0].atSec); assertEquals(5.0, n.actions[0].num("seconds"))
        assertEquals(listOf("a", "text=Learn"), n.actions[1].selectors()); assertEquals(2.0, n.actions[1].shotAfterSec)
        assertTrue(p.estimatedMinutes in 3..4)
    }

    @Test fun missingOptionalFieldsGetDefaults() {
        val p = SelfTestPlan.parse("""{"steps":[{"url":"https://a.example/"}]}""")
        assertNull(p.fallbackReason)
        assertEquals("unnamed plan", p.name); assertEquals(10.0, p.steps[0].waitSec); assertEquals(listOf(10.0), p.steps[0].shotsAtSec); assertEquals("https://a.example/", p.steps[0].label)
    }

    @Test fun malformedPlansFallBackToTheBaselineAndSayWhy() {
        for (bad in listOf(null, "", "{", "[1,2]", """{"steps": []}""", """{"name":"x"}""", """{"steps":[{"label":"no url"}]}""", """{"steps":[{"url":"ftp://x"}]}""",
            """{"steps":[{"url":"https://a.example/","wait":-1}]}""", """{"steps":[{"url":"https://a.example/","shots":["x"]}]}""", """{"steps":[1]}""", "{\"steps\":[]} trailing")) {
            val p = SelfTestPlan.parse(bad)
            assertNotNull(p.fallbackReason, "should fall back: $bad")
            assertEquals("Baseline", p.name)
            assertEquals(3, p.steps.size)
            assertEquals(listOf("https://en.wikipedia.org/wiki/Cat", "https://www.bbc.com/news", "https://www.timeanddate.com/worldclock/"), p.steps.map { it.url })
        }
    }

    @Test fun theReportSaysWhenTheBaselineStoodInForAMalformedPlan() {
        val d = Driver(SelfTestPlan.parse("{ nope"))
        d.runner.start()
        val r = d.runner.reportText()
        assertTrue(r.contains("plan: Baseline (version built-in)"))
        assertTrue(r.contains("PLAN PROBLEM: the plan is malformed:") && r.contains("the built-in baseline plan was used instead"))
        assertTrue(SelfTestPlan.parse(null).fallbackReason!!.contains("missing"))
    }

    @Test fun timelineOrdersEventsAndFindsTheEnd() {
        val s = SelfTestPlan.parse(good).steps[1]
        val t = SelfTestTimeline.of(s)
        assertEquals(120_000L, t.endMs)
        val kinds = t.events.map { it.kind to it.atMs }
        assertEquals(listOf(SelfTestTimeline.Kind.SHOT to 0L), kinds.take(1))
        assertTrue(kinds.contains(SelfTestTimeline.Kind.SHOW to 45_000L))
        assertTrue(kinds.contains(SelfTestTimeline.Kind.SHOT to 7_000L))   // 2 s after the tap at 5 s
        assertEquals(kinds.map { it.second }, kinds.map { it.second }.sorted())
    }

    @Test fun miniJsonReadsEscapesAndNumbers() {
        val v = MiniJson.parse("""{"a": "x\n\"y\"A", "b": [1, -2.5, 1e2, true, null], "c": {}}""") as Map<*, *>
        assertEquals("x\n\"y\"A", v["a"]); assertEquals(listOf(1.0, -2.5, 100.0, true, null), v["b"]); assertEquals(emptyMap<String, Any?>(), v["c"])
    }
}

class ShippedPlanTest {
    @Test fun theShippedPlanParsesAndHasABaselineAndThisBuildsSteps() {
        val f = java.io.File("../app/src/main/assets/selftest/plan.json")
        assertTrue(f.exists(), "plan.json not found at ${f.absolutePath}")
        val p = SelfTestPlan.parse(f.readText())
        assertNull(p.fallbackReason)
        assertTrue(p.name.isNotBlank() && p.version.isNotBlank() && p.buildNote.isNotBlank())
        assertTrue(p.steps.any { it.group == "baseline" } && p.steps.any { it.group == "this build" })
        val nyt = p.steps.first { it.url.contains("nytimes") }
        assertEquals(120.0, nyt.waitSec)
        assertEquals(listOf(0.0, 30.0, 60.0, 120.0), nyt.shotsAtSec)
        val mdn = p.steps.first { it.url.contains("mozilla") }
        assertEquals(List(4) { "tap-selector" }, mdn.actions.map { it.kind })
        // The mobile navigation panel must close again to uncover the theme toggle in the article toolbar.
        val (openNav, openLearn, closeNav, openTheme) = mdn.actions
        assertEquals("button.navigation__button", openNav.selectors().first())
        assertTrue(openLearn.selectors().first().contains("data-section='learn'"))
        assertTrue(closeNav.selectors().all { it.contains("[aria-expanded='true']") })
        assertEquals("button.color-theme__button", openTheme.selectors().first())
        val mdnScreenshots = SelfTestTimeline.of(mdn).events.filter { it.kind == SelfTestTimeline.Kind.SHOT }.map { it.atMs }
        assertEquals(listOf(7_000L, 14_000L, 19_000L, 22_000L, 30_000L), mdnScreenshots)
        assertTrue(closeNav.atSec < 19.0 && openTheme.atSec > 19.0)
        // the earlier steps stay in this order, the Google steps follow (typing, Enter, the first result, back, sign-in)
        val labels = p.steps.map { it.label }
        assertEquals(listOf("Wikipedia: Cat", "BBC News", "timeanddate: World Clock", "New York Times", "BBC News (after NYT)", "Wikipedia: Cat (after BBC)"), labels.take(6))
        assertTrue(labels[6].startsWith("MDN") && labels.subList(7, 11).all { it.startsWith("Google") })
        // Both YouTube controls open the same embed URL directly. Only step 15 sends a referrer.
        assertEquals(listOf("media: sample MP4 video", "media: sample WebM video", "media: sample MP3 audio", "YouTube: direct with test referrer"), labels.subList(11, 15))
        assertEquals("https://example.org/", p.steps[14].referrer)
        assertEquals(listOf("Cloudflare challenge: www.w3.org", "iframes: reCAPTCHA demo", "YouTube: direct without referrer"), labels.subList(15, 18))
        val cloudflare = p.steps[15]
        assertEquals(45.0, cloudflare.waitSec)
        assertEquals(listOf(4.0, 6.0, 10.0, 20.0, 30.0, 45.0), cloudflare.shotsAtSec)
        val mp4 = p.steps.first { it.label.startsWith("media: sample MP4") }
        assertEquals("https://samplelib.com/sample-mp4.html", mp4.url)
        val webm = p.steps.first { it.label.startsWith("media: sample WebM") }
        for (video in listOf(mp4, webm)) {
            val tap = video.actions.single()
            assertEquals("tap-media-play", tap.kind, video.label)
            assertEquals(listOf("video[controls]"), tap.selectors(), video.label)
            assertEquals(3.0, tap.atSec)
            assertEquals(35.0, video.waitSec)
            val shots = SelfTestTimeline.of(video).events.filter { it.kind == SelfTestTimeline.Kind.SHOT }.map { it.atMs }
            assertEquals(
                listOf(3_000L, 4_000L, 5_000L, 6_000L, 7_000L, 8_000L, 9_000L, 10_000L, 11_000L, 14_000L, 22_000L, 28_000L, 35_000L),
                shots
            )
            assertTrue(tap.atSec + checkNotNull(tap.shotAfterSec) !in video.shotsAtSec)
        }
        val audioTap = p.steps.first { it.label.startsWith("media: sample MP3") }.actions.single()
        assertEquals("tap-media-play", audioTap.kind)
        assertEquals(listOf("audio[controls]"), audioTap.selectors())
        assertEquals(3.0, audioTap.atSec)
        assertEquals(6.0, audioTap.shotAfterSec)
        val yt = p.steps[17]
        assertNull(yt.referrer)
        assertEquals(p.steps[14].url, yt.url)
        assertEquals(p.steps[14].actions.single().selectors(), yt.actions.single().selectors())
        assertEquals("tap-selector", yt.actions.single().kind); assertTrue(yt.actions.single().selectors().first().contains("ytp-large-play-button")); assertTrue(yt.shotsAtSec.size >= 3)
        // The mobile controls are a sibling of the video player. A tap must target Play itself.
        val overlay = Pipeline.layoutHtml("""<!doctype html><button aria-label="Play" id="outside"></button>
            <div id="movie_player"></div><div id="player-controls">
              <button id="share" aria-label="Share"></button><button id="en" aria-label="Play"><div></div></button>
              <div role="button" id="ko" aria-label="재생"></div>
              <div class="ytPlayerControlsPlayPauseButtonHost"><button id="other" aria-label="Lire"></button></div>
            </div>""", 411.0).doc
        val play = yt.actions.single().selectors().flatMap { CssParser.parseSelectorList(it) }
        val matches = overlay.documentElement!!.deepDescendants().filter { el -> play.any { it.matches(el) } }
        assertEquals(listOf("en", "ko", "other"), matches.map { it.getAttribute("id").orEmpty() }.toList())
        val captcha = p.steps.first { it.label.startsWith("iframes: reCAPTCHA") }
        assertEquals("https://www.google.com/recaptcha/api2/demo", captcha.url)
        assertEquals("iframe[title*=reCAPTCHA] >>> #recaptcha-anchor", captcha.actions.single().selectors().first())
        assertTrue(yt.url.startsWith("https://www.youtube.com/embed/"))
        assertEquals(20, p.steps.size)
        val fixtures = p.steps.filter { it.url == MemoryFixture.URL }
        assertEquals(p.steps.takeLast(2), fixtures)
        assertEquals(listOf("Memory: offline article list", "Memory: offline article list (repeat)"), fixtures.map { it.label })
        assertEquals(fixtures.first().waitSec, fixtures.last().waitSec)
        assertEquals(fixtures.first().shotsAtSec, fixtures.last().shotsAtSec)
        val typing = p.steps.first { it.label.startsWith("Google: type") }
        assertEquals(listOf("type", "key"), typing.actions.map { it.kind })
        assertEquals("textarea[name=q]", typing.actions.first().selectors().single())
        assertEquals("cat", typing.actions.first().str("text"))
        val results = p.steps.first { it.url == "https://www.google.com/search?q=cat" }
        assertEquals(listOf("tap-selector", "back"), results.actions.map { it.kind })
        assertEquals(listOf(6.0, 14.0, 20.0), results.shotsAtSec.filter { it <= results.actions.first().atSec })
        assertEquals(true, results.actions.last().params["onlyIfNavigated"])
        assertTrue(p.steps.all { it.check?.isNotBlank() == true })
        assertTrue(p.steps.none { s -> s.actions.any { it.kind !in setOf("reload", "hide-and-show", "scroll", "tap-selector", "tap-media-play", "back", "wait", "stop-scripts-check", "type", "key") } })
    }

    @Test fun baselineAndRepeatNewsVisitsCaptureTheSameEarlyAndSettledViews() {
        val f = java.io.File("../app/src/main/assets/selftest/plan.json")
        val plan = SelfTestPlan.parse(f.readText())
        val shotSchedules = mapOf(
            "https://www.bbc.com/news" to listOf(0L, 6_000L, 15_000L),
            "https://en.wikipedia.org/wiki/Cat" to listOf(0L, 6_000L, 10_000L)
        )
        for ((url, expectedShots) in shotSchedules) {
            val visits = plan.steps.filter { it.url == url }
            assertEquals(listOf("baseline", "this build"), visits.map { it.group })
            for (visit in visits) {
                val timeline = SelfTestTimeline.of(visit)
                val shots = timeline.events.filter { it.kind == SelfTestTimeline.Kind.SHOT }.map { it.atMs }
                assertEquals(expectedShots, shots, visit.label)
                assertEquals(expectedShots.last(), timeline.endMs, visit.label)
            }
        }
    }
}

/** The emulator's plan (scripts/emulator) and the slow-device scaling used with it. */
class EmulatorPlanTest {
    @Test fun theEmulatorPlanParsesAndOnlyUsesLocalPages() {
        val f = java.io.File("../scripts/emulator/emulator-plan.json")
        assertTrue(f.exists(), "emulator-plan.json not found at ${f.absolutePath}")
        val p = SelfTestPlan.parse(f.readText())
        assertNull(p.fallbackReason)
        assertTrue(p.steps.all { it.url.startsWith("http://localhost:8000/") })
        val pages = java.io.File("../scripts/emulator/pages")
        for (s in p.steps) assertTrue(java.io.File(pages, s.url.substringAfter("8000/").substringBefore('?')).isFile, "no page for ${s.url}")
    }

    @Test fun scaledMultipliesEveryTime() {
        val p = SelfTestPlan.parse("""{"name":"n","version":"v","steps":[{"url":"http://a/","wait":5,"shots":[1,5],"actions":[{"at":2,"do":"hide-and-show","seconds":3,"shot":1},{"at":3,"do":"tap-selector","selector":"#x","fx":0.5}]}]}""")
        val q = p.scaled(10.0)
        val s = q.steps.single()
        assertEquals(50.0, s.waitSec); assertEquals(listOf(10.0, 50.0), s.shotsAtSec)
        assertEquals(20.0, s.actions[0].atSec); assertEquals(30.0, s.actions[0].num("seconds")); assertEquals(10.0, s.actions[0].shotAfterSec)
        assertEquals(30.0, s.actions[1].atSec); assertEquals(0.5, s.actions[1].num("fx")); assertEquals("#x", s.actions[1].selectors().single())
        assertTrue(p.scaled(1.0) === p)
    }

    @Test fun timeScaleLeavesThePhoneAloneAndStretchesTheBudgets() {
        val page = app.palladium.engine.page.Page
        assertEquals(1.0, page.timeScale)
        assertEquals(5000L, page.scaledMs(5000L))
        page.timeScale = 10.0
        try {
            assertEquals(50_000L, page.scaledMs(5000L))
            val platform = object : app.palladium.engine.page.Platform {
                override val measurer = object : app.palladium.engine.layout.TextMeasurer {
                    override fun width(text: String, font: app.palladium.engine.layout.FontSpec): Double = text.length * 8.0
                    override fun ascent(font: app.palladium.engine.layout.FontSpec) = 12.0
                    override fun descent(font: app.palladium.engine.layout.FontSpec) = 4.0
                }
                override fun decodeImage(bytes: ByteArray, mime: String): app.palladium.engine.layout.ImageInfo? = null
                override fun log(msg: String) {}
            }
            val p = app.palladium.engine.page.Page(platform, app.palladium.engine.net.HttpClient())
            assertEquals(50_000L, p.scriptBudgetMs); assertEquals(150_000L, p.scriptTimeoutMs)
            page.timeScale = 1.0
            assertEquals(5000L, app.palladium.engine.page.Page(platform, app.palladium.engine.net.HttpClient()).scriptBudgetMs)
        } finally { page.timeScale = 1.0 }
    }
}
