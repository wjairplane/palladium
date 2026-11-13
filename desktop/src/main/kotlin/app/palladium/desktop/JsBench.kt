package app.palladium.desktop

import app.palladium.engine.js.JsShell
import app.palladium.engine.js.Realm

/**
 * Micro-benchmarks of the script VM: calls, property access, array loops, string building, closures, and compiling a large script.
 * Each runs 5 times in one realm (best time and the bytes the run allocated). Usage: JsBench [name-filter]
 */
object JsBench {
    private val cases = linkedMapOf(
        "calls" to "function fib(n) { return n < 2 ? n : fib(n - 1) + fib(n - 2) } fib(25)",
        "method calls" to "var o = { v: 0, inc(d) { this.v += d; return this } }; for (var i = 0; i < 600000; i++) o.inc(1)",
        "property access" to "var o = { a: 1, b: 2, c: 3, d: 4 }; var s = 0; for (var i = 0; i < 1000000; i++) { s += o.a + o.b + o.c + o.d; o.a = i & 7 }",
        "array loops" to "var a = []; for (var i = 0; i < 300000; i++) a.push(i); var s = 0; for (var i = 0; i < a.length; i++) s += a[i]; a.map(function (x) { return x * 2 }).filter(function (x) { return x % 3 == 0 }).reduce(function (p, c) { return p + c }, 0)",
        "string building" to "var s = ''; for (var i = 0; i < 20000; i++) s += 'x' + i; var p = []; for (var i = 0; i < 100000; i++) p.push('a' + i); p.join(',').length + s.length",
        "numbers to strings" to "var t = 0; for (var i = 0; i < 200000; i++) t += String(i * 0.25).length + String(i / 7).length + (i * 1.1).toFixed(2).length + String(i * 3).length; t",
        "closures" to "function mk() { var n = 0; return function () { return ++n } } var f = mk(), t = 0; for (var i = 0; i < 600000; i++) t += f(); var g = []; for (var i = 0; i < 20000; i++) g.push(mk())",
        "arguments and spread" to "function sum() { var s = 0; for (var i = 0; i < arguments.length; i++) s += arguments[i]; return s } function f(...r) { return sum(...r) } var t = 0; for (var i = 0; i < 100000; i++) t += f(1, 2, 3, 4)",
        "compile" to "COMPILE",
    )

    @JvmStatic fun main(args: Array<String>) {
        val filter = args.getOrNull(0)
        val mx = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        // a large script made of many small functions, to time parsing and compiling
        val big = buildString { for (i in 0 until 1500) append("function f$i(a, b) { var x = a + b * $i; if (x > 10 && a !== b) { return [x, 'k$i', { p: a, q: b }].length } for (var j = 0; j < 3; j++) x += j; return x >> 1 }\n") }
        val t = Thread(null, {
            for ((name, src0) in cases) {
                if (filter != null && !name.contains(filter)) continue
                var best = Long.MAX_VALUE; var bytes = 0L
                val r = Realm(); JsShell.installConsole(r) { }
                for (i in 0 until 5) {
                    val src = if (src0 == "COMPILE") "(function () {" + big + "})" else src0
                    val a0 = mx.getThreadAllocatedBytes(Thread.currentThread().id); val t0 = System.nanoTime()
                    // compiling: a fresh realm each time, so nothing is shared
                    if (src0 == "COMPILE") Realm().runScript(src + "\n;" + i) else r.runScript(src)
                    val ms = (System.nanoTime() - t0) / 1_000_000
                    if (ms < best) { best = ms; bytes = mx.getThreadAllocatedBytes(Thread.currentThread().id) - a0 }
                }
                println("%-22s %6d ms  %7.1f MB".format(name, best, bytes / 1048576.0))
            }
        }, "bench", 512L * 1024 * 1024)
        t.start(); t.join()
    }
}
