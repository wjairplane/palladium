package app.palladium.engine

import app.palladium.engine.js.*
import kotlin.test.*

/**
 * Multi-file module graphs (resources `js/modgraph/<case>/`): the console output of `main.mjs` must equal what Node 22 printed for the
 * same files (`expected.txt`, made with `node main.mjs` in the case's directory).
 */
class ModuleGraphTest {
    private fun <T> onBigStack(body: () -> T): T {
        var out: Result<T>? = null
        val t = Thread(null, { out = runCatching(body) }, "js-test", 256L * 1024 * 1024)
        t.start(); t.join()
        return out!!.getOrThrow()
    }
    private fun res(path: String) = ModuleGraphTest::class.java.getResource("/js/modgraph/$path")?.readText()

    private fun run(case: String): List<String> = onBigStack {
        val out = ArrayList<String>()
        val r = Realm().also { JsShell.installConsole(it) { s -> out.add(s) }; it.errorReporter = { v -> out.add("Uncaught " + JsShell.inspect(v, 0)) } }
        val loader = SyncModuleLoader(r) { url -> res(url.removePrefix("https://example.test/")) }
        val rec = loader.load("https://example.test/$case/main.mjs")
        r.runModule(rec)
        out
    }

    private fun check(case: String) = assertEquals(res("$case/expected.txt")!!.trimEnd().lines(), run(case).joinToString("\n").lines())

    @Test fun basicExportsAndImports() = check("basic")
    @Test fun liveBindingsAndNamespaceObjects() = check("live")
    @Test fun cyclesTdzAndHoistedFunctions() = check("cycle")
    @Test fun evaluationOrderIsDepthFirstPostOrder() = check("order")
    @Test fun starExportsAndAmbiguity() = check("star")
    @Test fun errorsAreCachedAndRethrown() = check("errors")
    @Test fun dynamicImport() = check("dynamic")
    @Test fun topLevelAwaitOrdering() = check("tla")
}
