package app.palladium.engine

import app.palladium.engine.js.JsShell
import app.palladium.engine.js.Realm
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

class JsTest {
    private fun resource(name: String): String = JsTest::class.java.getResource("/js/$name")!!.readText()

    /** Runs a script (with the shared harness prepended) on a big-stack thread; returns console output. */
    private fun runScript(src: String): List<String> {
        val out = ArrayList<String>()
        var failure: Throwable? = null
        val t = Thread(null, {
            try {
                val r = Realm()
                JsShell.installConsole(r) { out.add(it) }
                r.errorReporter = { out.add("Uncaught " + JsShell.inspect(it, 0)) }
                r.runScript(resource("harness.js") + "\n" + src)
            } catch (e: Throwable) { failure = e }
        }, "js-test", 256L * 1024 * 1024)
        t.start(); t.join()
        failure?.let { throw it }
        return out
    }

    private fun check(file: String) {
        val out = runScript(resource(file))
        val problems = out.filter { it.startsWith("FAIL") || it.startsWith("Uncaught") }
        if (problems.isNotEmpty()) fail("$file:\n" + problems.joinToString("\n"))
        assertTrue(out.any { it.startsWith("DONE") }, "$file did not finish: $out")
    }

    @Test fun language() = check("language.js")
    @Test fun asyncAndBuiltins() = check("async.js")

    @Test fun evalReturnsCompletionValue() {
        val r = Realm()
        assertTrue(r.evalScript("1 + 2") == 3.0)
    }
}
