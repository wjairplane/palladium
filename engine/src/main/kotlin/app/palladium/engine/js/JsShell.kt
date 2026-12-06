package app.palladium.engine.js

/** Tiny command-line runner used for development: `JsShell file.js`. */
object JsShell {
    fun installConsole(r: Realm, out: (String) -> Unit) {
        val c = JSObject(r.objectProto)
        fun fmt(a: Array<Any?>) = a.joinToString(" ") { v -> if (v is String) v else inspect(v, 0) }
        for (n in listOf("log", "info", "warn", "error", "debug")) r.method(c, n, 0) { _, a, _ -> out(fmt(a)); Undefined }
        r.global.defineData("console", c, PWC)
        r.method(r.global, "print", 0) { _, a, _ -> out(fmt(a)); Undefined }
    }

    fun inspect(v: Any?, depth: Int): String = when (v) {
        is String -> if (depth == 0) v else "'$v'"
        is JSArray -> if (depth > 2) "[Array]" else "[ " + (0 until v.length.toInt()).joinToString(", ") { inspect(v.getIndex(it), depth + 1) } + " ]"
        is JSFunctionBase -> "[Function: ${v.getOwnData("name")}]"
        is JSError -> JS.toStringSafe(v.get("stack"))
        is JSObject -> if (depth > 2) "[Object]" else "{ " + v.ownKeys().filter { v.isEnumerableOwn(it) }.joinToString(", ") { "${it}: ${inspect(v.get(it, v), depth + 1)}" } + " }"
        else -> JS.toStringSafe(v)
    }

    @JvmStatic fun main(args: Array<String>) {
        if (System.getenv("JS_TRACE_CAUGHT") == "1") JsDebug.caught = { ex, f -> System.err.println("caught: " + JsDebug.describeCaught(ex, f)) }
        if (System.getenv("JS_TRACE_EVAL") == "1") JsDebug.evalSource = { System.err.println("eval: len=" + it.length + " " + it.take(300).replace('\n', ' ')) }
        val r = Realm()
        installConsole(r) { println(it) }
        r.errorReporter = { println("Uncaught " + inspect(it, 0)) }
        val src = java.io.File(args[0]).readText()
        val t = Thread(null, { r.runScript(src, args[0]) }, "js", 512L * 1024 * 1024)
        t.start(); t.join()
    }
}
