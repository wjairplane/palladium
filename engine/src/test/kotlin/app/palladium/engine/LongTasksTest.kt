package app.palladium.engine

import app.palladium.engine.layout.*
import app.palladium.engine.net.HttpClient
import app.palladium.engine.page.*
import org.junit.jupiter.api.Timeout
import kotlin.test.*

/**
 * A callback that outruns its budget on a visible live page (React's synchronous hydration on a slow phone) is not ended at once, only
 * at a hard cap, and when it is ended its `finally` blocks run (React's scheduler resets its flags in one) while no `catch` sees it.
 */
@Timeout(60)
class LongTasksTest {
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
    private val opened = ArrayList<Page>()
    private val extendBefore = Page.extendLongTasks; private val capBefore = Page.longTaskCapMs
    @AfterTest fun cleanUp() { opened.forEach { it.shutdown() }; Page.extendLongTasks = extendBefore; Page.longTaskCapMs = capBefore }

    private fun live(js: String, budgetMs: Long): Page {
        val p = Page(platform, HttpClient()).also { it.javascriptEnabled = true; it.liveScripts = true; it.scriptBudgetMs = budgetMs; opened.add(it) }
        p.loadHtml("<head><title></title></head><body><p id=n>0</p><script>$js</script></body>", "https://example.test/")
        p.startTimers()
        return p
    }
    private fun n(p: Page): String = synchronized(p) { p.doc.getElementById("n")!!.textContent }
    private fun waitUntil(what: String, ms: Long = 8000, cond: () -> Boolean) {
        val end = System.nanoTime() + ms * 1_000_000
        while (!cond()) { if (System.nanoTime() > end) fail("timed out waiting for $what; log=${logs.takeLast(5)}"); Thread.sleep(5) }
    }
    private val spin = "function spin(ms) { var t = Date.now(); while (Date.now() - t < ms) {} }"

    @Test fun aCallbackOverItsBudgetFinishesWhileTheCapIsNotReached() {
        val p = live("$spin setTimeout(function () { spin(900); document.getElementById('n').textContent = 'finished' }, 10)", budgetMs = 300)   // callback budget 150 ms
        waitUntil("the long callback") { n(p) == "finished" }
        assertTrue(logs.none { "ran too long" in it }, logs.toString())
    }

    @Test fun withoutTheExtensionTheSameCallbackIsEnded() {
        Page.extendLongTasks = false
        val p = live("$spin setTimeout(function () { spin(900); document.getElementById('n').textContent = 'finished' }, 10)", budgetMs = 300)
        waitUntil("the kill") { logs.any { "ran too long" in it } }
        Thread.sleep(300)
        assertEquals("0", n(p))
    }

    @Test fun anEndlessLoopEndsAtTheCapAndLaterTimersStillRun() {
        Page.longTaskCapMs = 700
        val p = live("setTimeout(function () { while (true) {} }, 10); setTimeout(function () { document.getElementById('n').textContent = 'later timer' }, 40)", budgetMs = 300)
        waitUntil("the later timer", 10_000) { n(p) == "later timer" }
        assertTrue(logs.any { "ran too long" in it })
    }

    @Test fun finallyBlocksRunWhenTheBudgetEndsAScriptAndCatchBlocksDoNot() {
        Page.extendLongTasks = false
        val p = live("var scheduling = true; setTimeout(function () { try { try { while (true) {} } catch (e) { document.title += 'caught' } finally { scheduling = false; document.title += 'inner' } } finally { document.title += '+outer' } }, 10);" +
            "setTimeout(function () { document.getElementById('n').textContent = 'scheduler ' + (scheduling ? 'stuck' : 'free') + ' ' + document.title }, 600)", budgetMs = 300)
        waitUntil("the second timer") { n(p) != "0" }
        assertEquals("scheduler free inner+outer", n(p))
    }

    @Test fun aFinallyThatLoopsForeverIsCutToo() {
        Page.extendLongTasks = false
        val p = live("setTimeout(function () { try { while (true) {} } finally { while (true) {} } }, 10); setTimeout(function () { document.getElementById('n').textContent = 'alive' }, 700)", budgetMs = 300)
        waitUntil("the second timer", 10_000) { n(p) == "alive" }
    }
}
