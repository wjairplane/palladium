package app.palladium.desktop

import app.palladium.engine.js.JsShell
import app.palladium.engine.js.Realm

/** Runs a script file in a bare realm (console.log and print go to stdout), for checking engine semantics. A file ending in .mjs runs as a module (imports are loaded from disk). Usage: JsRun <file.js|file.mjs> */
object JsRun {
    @JvmStatic fun main(args: Array<String>) {
        val src = java.io.File(args[0]).readText()
        val t = Thread(null, {
            val r = Realm(); JsShell.installConsole(r) { println(it) }
            r.errorReporter = { println("Uncaught " + JsShell.inspect(it, 0)) }
            try {
                if (args[0].endsWith(".mjs")) {
                    val loader = app.palladium.engine.js.SyncModuleLoader(r) { u -> try { java.io.File(java.net.URI(u)).readText() } catch (e: Exception) { null } }
                    r.runModule(loader.load(java.io.File(args[0]).absoluteFile.toURI().toString()))
                } else r.runScript(src)
            } catch (e: app.palladium.engine.js.JSException) { println("Uncaught " + JsShell.inspect(e.value, 0)) } catch (e: Throwable) { println("failed: $e") }
        }, "js", 256L * 1024 * 1024)
        t.start(); t.join()
    }
}
