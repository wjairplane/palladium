package app.palladium.engine

import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.*

/** Every kind of runaway script must end by the time budget (or at once on shutdown), never hang the load or the app. */
@Timeout(60)
class ScriptInterruptTest {
    private val logs = java.util.Collections.synchronizedList(ArrayList<String>())
    private val platform = object : Platform {
        override val measurer = object : TextMeasurer {
            override fun width(text: String, font: FontSpec): Double = text.length * 8.0
            override fun ascent(font: FontSpec) = 12.0
            override fun descent(font: FontSpec) = 4.0
        }
        override fun decodeImage(bytes: ByteArray, mime: String): ImageInfo? = null
        override fun log(msg: String) { logs.add(msg) }
    }
    private val budget = 250L

    private fun titleOf(p: Page) = p.doc.getElementsByTagName("title").firstOrNull()?.textContent ?: ""
    private fun newPage() = Page(platform, HttpClient()).also { it.javascriptEnabled = true; it.scriptBudgetMs = budget }

    /** Runs [js] as the first script and a marker script after it; returns the page and how long loading took. */
    private fun runaway(js: String): Pair<Page, Long> {
        val p = newPage()
        val t0 = System.nanoTime()
        p.loadHtml("<head><title></title></head><body><script>$js</script><script>document.title += '|after'</script></body>", "https://example.test/")
        return p to (System.nanoTime() - t0) / 1_000_000
    }

    private fun assertStops(name: String, js: String, expectTitle: String? = "|after") {
        val (p, ms) = runaway(js)
        try {
            assertTrue(ms < 4 * budget + 2000, "$name took ${ms}ms")
            if (expectTitle != null) assertEquals(expectTitle, titleOf(p), "$name; log=${logs.takeLast(5)}")
        } finally { p.shutdown() }
    }
    private fun assertTitle(js: String, expected: String) { val (p, _) = runaway(js); try { assertEquals(expected, titleOf(p)) } finally { p.shutdown() } }

    // ---- loops and calls
    @Test fun whileTrue() = assertStops("while", "while(true){}")
    @Test fun forEver() = assertStops("for", "for(;;){}")
    @Test fun doWhile() = assertStops("do", "do{}while(true)")
    @Test fun continueThroughFinally() = assertStops("continue/finally", "outer: while(true){ try { continue outer } finally {} }")
    @Test fun loopOfCalls() = assertStops("calls", "function f(){ return g() } function g(){ return 1 } while(true){ f() }")
    @Test fun forOfOverEndlessIterator() = assertStops("for-of", "for (var x of { [Symbol.iterator]() { return { next(){ return {value:1, done:false} } } } }) {}")
    @Test fun spreadOfEndlessGenerator() = assertStops("spread", "var a=[...(function*(){ while(true) yield 1 })()]")
    @Test fun arrayFromEndlessIterator() = assertStops("Array.from", "Array.from({ [Symbol.iterator]() { return { next(){ return {value:1, done:false} } } } })")
    @Test fun nativeLoopOverCallbacks() = assertStops("callbacks", "Array.from({length: 1e9}, function(){ return 0 })")
    @Test fun forEachOverHugeSparseArray() = assertStops("forEach", "new Array(1e9).forEach(function(){})")
    @Test fun fillHugeArray() = assertStops("fill", "new Array(4e9).fill(0)")
    @Test fun reduceOverHugeArrayLike() = assertStops("reduce", "Array.prototype.reduce.call({length:1e9}, function(x){ return x }, 0)")
    @Test fun sortWithLoopingComparator() = assertStops("sort", "[3,2,1].sort(function(){ while(true){} })")
    @Test fun getterThatLoops() = assertStops("getter", "var o={ get x(){ while(true){} } }; o.x")
    @Test fun toStringThatLoops() = assertStops("toString", "String({ toString(){ for(;;){} } })")

    // ---- recursion
    @Test fun infiniteRecursionIsARangeError() = assertTitle("function f(){ f() } try { f() } catch (e) { document.title = 'r:' + (e instanceof RangeError) }", "r:true|after")
    @Test fun recursionBombWithCatchStops() = assertStops("bomb", "function f(){ try { f() } catch(e) { f() } } f()")
    @Test fun recursionThroughNativeIsARangeError() = assertTitle("function f(){ [1].forEach(f) } try { f() } catch(e) { document.title = 'r:' + (e instanceof RangeError) }", "r:true|after")
    @Test fun deeplyNestedJsonAndJoin() {
        val (p, _) = runaway("var a=[]; for (var i=0;i<200000;i++) a=[a]; try { JSON.stringify(a) } catch(e) { document.title += 'j' } try { String(a) } catch(e) { document.title += 's' }")
        assertTrue(titleOf(p).endsWith("|after"), "title=${titleOf(p)} log=${logs.takeLast(6)}"); p.shutdown()
    }

    // ---- native builtins
    @Test fun catastrophicRegexBacktracking() = assertStops("regex", "/(a+)+\\1b/.test('a'.repeat(40))")
    @Test fun catastrophicRegexWithNestedGroups() = assertStops("regex 2", "/(a*)+\\1\$/.test('a'.repeat(40) + 'c')")
    @Test fun catastrophicRegexInSplitAndReplace() = assertStops("regex split", "('a'.repeat(40)).split(/(a+)+\\1b/); ('a'.repeat(40)).replace(/(a+)+\\1b/g, 'z')")
    @Test fun hugeRepeatIsARangeError() = assertTitle("try { 'x'.repeat(1e9) } catch (e) { document.title = 'r:' + (e instanceof RangeError) }", "r:true|after")
    @Test fun hugeJoinStops() = assertStops("join", "try { new Array(1e9).join() } catch (e) { document.title = 'r:' + (e instanceof RangeError) }", null)
    @Test fun doublingStringIsARangeError() = assertTitle("var s='x'; try { while(true) s += s } catch (e) { document.title = 'r:' + (e instanceof RangeError) }", "r:true|after")
    @Test fun unboundedMemoryEndsCleanly() {
        val (p, ms) = runaway("var a=[]; while(true) a.push(new Array(90000))")
        assertTrue(ms < 20000, "took ${ms}ms")
        p.shutdown()
    }

    // ---- microtasks
    @Test fun endlessMicrotaskChain() = assertStops("microtasks", "function f(){ Promise.resolve().then(f) } f()")
    @Test fun endlessAwaitLoop() = assertStops("await", "(async function(){ while(true) await null })()")
    @Test fun endlessThenChain() = assertStops("then", "var p=Promise.resolve(); function g(){ return p.then(g) } g()")

    // ---- the page's own try/catch/finally must not swallow a termination
    // a script the budget ends is not catchable, but its finally blocks run (React's scheduler resets its flags in one)
    @Test fun terminationCannotBeCaughtButFinallyBlocksRun() = assertTitle("try { while(true){} } catch (e) { document.title = 'caught' } finally { document.title += 'finally' } document.title += 'continued'", "finally|after")
    @Test fun terminationCannotBeCaughtInsideCallbacksButTheirFinallyRuns() = assertTitle("try { [1,2].forEach(function(){ try { while(true){} } catch(e) { document.title += 'in' } finally { document.title += 'fin' } }) } catch (e) { document.title += 'out' }", "fin|after")

    // ---- load deadline and shutdown
    @Test fun manySlowScriptsStopAtTheLoadDeadlineAndNothingKeepsRunning() {
        val p = newPage(); p.scriptTimeoutMs = 700
        val t0 = System.nanoTime()
        p.loadHtml("<body>" + "<script>while(true){}</script><script>console.log('tick')</script>".repeat(10) + "</body>", "https://example.test/")
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue(ms < 2500, "took ${ms}ms")
        val before = logs.count { it == "console: tick" }
        Thread.sleep(500)
        assertEquals(before, logs.count { it == "console: tick" }, "scripts still running after the load returned")
        assertTrue(before < 10, "all scripts ran")
        p.shutdown()
    }

    @Test fun aLivePagesScriptsGoOnPastTheLoadDeadline() {
        val p = newPage(); p.liveScripts = true; p.scriptBudgetMs = 1000; p.scriptTimeoutMs = 300
        val t0 = System.nanoTime()
        p.loadHtml("<head><title></title></head><body>" + "<script>var e = Date.now() + 250; while (Date.now() < e) {}</script>".repeat(20) + "<script>document.title = 'done'</script></body>", "https://example.test/")
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue(ms < 3000, "the load waited ${ms}ms"); assertEquals("", titleOf(p), "the load ended before the scripts did")
        val end = System.currentTimeMillis() + 10000
        while (titleOf(p) != "done" && System.currentTimeMillis() < end) Thread.sleep(20)
        assertEquals("done", titleOf(p), "the remaining scripts ran after the load")
        assertTrue(logs.any { it.startsWith("scripts:") && "scripts go on" in it }, logs.joinToString("\n"))
        assertTrue(logs.none { "stopping it" in it || "ran too long" in it })
        p.shutdown()
    }

    private fun assertShutdownStops(js: String) {
        val p = newPage(); p.scriptBudgetMs = 60_000; p.scriptTimeoutMs = 60_000
        val done = CountDownLatch(1)
        Thread { p.loadHtml("<body><script>$js</script></body>", "https://example.test/"); done.countDown() }.also { it.isDaemon = true; it.start() }
        Thread.sleep(300)
        val t0 = System.nanoTime()
        p.shutdown()
        assertTrue(done.await(2, TimeUnit.SECONDS), "not stopped by shutdown: $js")
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 1000, "slow to stop: $js")
    }
    @Test fun shutdownStopsALoop() = assertShutdownStops("while(true){}")
    @Test fun shutdownStopsRegex() = assertShutdownStops("/(a+)+\\1b/.test('a'.repeat(40))")
    @Test fun shutdownStopsNativeLoops() { assertShutdownStops("new Array(4e9).fill(0)"); assertShutdownStops("Array.from({length: 1e9}, function(){ return 0 })") }
    @Test fun shutdownStopsMicrotaskChain() = assertShutdownStops("function f(){ Promise.resolve().then(f) } f()")
}
