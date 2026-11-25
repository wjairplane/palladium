package app.palladium.desktop

import app.palladium.engine.html.Html
import app.palladium.engine.js.JsShell
import app.palladium.engine.js.Realm
import app.palladium.engine.js.dom.DomBindings
import java.io.File

/**
 * Benchmarks of the script VM: micro cases (calls, property access, array loops, strings, closures, numbers) and cases shaped like real page
 * code (a React-like render, styled-components' hash, a jQuery-like DOM walk, JSON, a regex tokenizer, compiling a real bundle). Each case runs
 * several times in one realm; the line shows the best time and the bytes the best run allocated.
 *
 *   JsBench [name-filter]                  one line per case
 *   JsBench [filter] --out <file>          also writes "name<TAB>ms<TAB>MB" lines
 *   JsBench --compare <before> <after>     table of two such files with the ratio per case (lower is faster)
 * The bundle case reads the largest scripts of a LoadProfile snapshot (JSBENCH_SNAP=<dir>, default /tmp/claude-0/snap/bbc) and is skipped without one.
 */
object JsBench {
    private class Case(val name: String, val src: String, val runs: Int = 5, val dom: String? = null)

    private val domPage = buildString {
        append("<html><body><div id=root>")
        for (i in 0 until 300) { append("<section class='s${i % 5}' data-i='$i'><h3>Title $i</h3><ul>"); for (j in 0 until 8) append("<li class='item${j % 3}'><a href='/p/$i/$j'>link $j</a><span>t$j</span></li>"); append("</ul></section>") }
        append("</div></body></html>")
    }

    private val cases = listOf(
        Case("calls", "function fib(n) { return n < 2 ? n : fib(n - 1) + fib(n - 2) } fib(25)"),
        Case("method calls", "var o = { v: 0, inc(d) { this.v += d; return this } }; for (var i = 0; i < 600000; i++) o.inc(1)"),
        Case("property access", "var o = { a: 1, b: 2, c: 3, d: 4 }; var s = 0; for (var i = 0; i < 1000000; i++) { s += o.a + o.b + o.c + o.d; o.a = i & 7 }"),
        Case("array loops", "var a = []; for (var i = 0; i < 300000; i++) a.push(i); var s = 0; for (var i = 0; i < a.length; i++) s += a[i]; a.map(function (x) { return x * 2 }).filter(function (x) { return x % 3 == 0 }).reduce(function (p, c) { return p + c }, 0)"),
        Case("string building", "var s = ''; for (var i = 0; i < 20000; i++) s += 'x' + i; var p = []; for (var i = 0; i < 100000; i++) p.push('a' + i); p.join(',').length + s.length"),
        Case("numbers to strings", "var t = 0; for (var i = 0; i < 200000; i++) t += String(i * 0.25).length + String(i / 7).length + (i * 1.1).toFixed(2).length + String(i * 3).length; t"),
        Case("closures", "function mk() { var n = 0; return function () { return ++n } } var f = mk(), t = 0; for (var i = 0; i < 600000; i++) t += f(); var g = []; for (var i = 0; i < 20000; i++) g.push(mk())"),
        Case("arguments and spread", "function sum() { var s = 0; for (var i = 0; i < arguments.length; i++) s += arguments[i]; return s } function f(...r) { return sum(...r) } var t = 0; for (var i = 0; i < 100000; i++) t += f(1, 2, 3, 4)"),
        // ---- shaped like page code
        Case("react render", """
            function h(type, props) { var children = []; for (var i = 2; i < arguments.length; i++) children.push(arguments[i]); return { type: type, props: props || {}, key: null, ref: null, children: children } }
            function Item(p) { return h('li', { className: 'item ' + (p.i % 2 ? 'odd' : 'even') + (p.done ? ' done' : ''), id: 'n' + p.i, 'data-i': p.i }, h('span', { title: 't' + p.i }, 'text ' + p.i), h('a', { href: '/x/' + p.i, className: 'link' }, 'go')) }
            function render(n) {
              var items = []; for (var i = 0; i < n; i++) items.push({ i: i, label: 'item ' + i, done: i % 3 === 0 });
              var tree = items.filter(function (x) { return !x.done }).map(function (x) { return Item(x) });
              var total = 0;
              tree.forEach(function (t) {
                var ks = Object.keys(t.props); for (var k = 0; k < ks.length; k++) total += String(t.props[ks[k]]).length;
                var p2 = Object.assign({}, t.props, { extra: 1 }); var p3 = { ...p2, more: 2 }; total += p3.more + t.children.length;
              });
              return total
            }
            var t = 0; for (var r = 0; r < 30; r++) t += render(1500); t
        """.trimIndent()),
        Case("styled hash", """
            function hash(str) { var h = 5381, i = str.length; while (i) h = (h * 33) ^ str.charCodeAt(--i); return h >>> 0 }
            var s = ''; for (var i = 0; i < 100; i++) s += 'color:red;padding:' + i + 'px;margin:0 auto;';
            var t = 0; for (var r = 0; r < 300; r++) t = (t + hash(s + r)) | 0; t
        """.trimIndent()),
        Case("switch and finally", """
            var cnt = 0;
            function op(k, a) { switch (k & 7) { case 0: return a + 1; case 1: return a - 1; case 2: return a * 2; case 3: return a >> 1; case 4: return a ^ 5; case 5: return a | 1; case 6: return a & 255; default: return a } }
            function guarded(k, a) { try { return op(k, a) } finally { cnt++ } }
            var a = 1; for (var i = 0; i < 400000; i++) a = guarded(i, a); a + cnt
        """.trimIndent()),
        Case("classes and getters", """
            (function () { class P { constructor(x, y) { this.x = x; this.y = y } get len() { return this.x * this.x + this.y * this.y } add(o) { return new P(this.x + o.x, this.y + o.y) } }
            class Q extends P { constructor(x, y) { super(x, y); this.tag = 'q' } scale(k) { return new Q(this.x * k, this.y * k) } }
            var acc = new Q(0, 0), s = 0; for (var i = 0; i < 150000; i++) { acc = acc.add(new Q(1, 2)); s += acc.len & 15 } return s })()
        """.trimIndent()),
        Case("dom walk", """
            function walk(n, f) { f(n); for (var c = n.firstChild; c; c = c.nextSibling) walk(c, f) }
            var root = document.getElementById('root'), cnt = 0, links = 0;
            for (var r = 0; r < 6; r++) {
              walk(root, function (n) { cnt++; if (n.nodeType === 1 && n.tagName === 'A') links++ });
              var lis = root.querySelectorAll('li.item1'); for (var i = 0; i < lis.length; i++) { var li = lis[i]; li.parentNode.className; li.children.length; li.getAttribute('class') }
              var secs = root.children; for (var i = 0; i < secs.length; i++) { secs[i].getAttribute('data-i'); secs[i].querySelector('h3').textContent }
            }
            cnt + links
        """.trimIndent(), dom = domPage),
        Case("json", """
            var big = []; for (var i = 0; i < 3000; i++) big.push({ id: i, name: 'name ' + i, tags: ['a', 'b', 'c' + i], nested: { x: i * 1.5, y: null, z: true, s: 'q"uo\\te\n' }, list: [1, 2, 3, 4, 5] });
            var n = 0; for (var r = 0; r < 4; r++) { var s = JSON.stringify(big); n += s.length; n += JSON.parse(s).length } n
        """.trimIndent(), runs = 3),
        Case("regex tokenizer", """
            var text = ''; for (var i = 0; i < 400; i++) text += 'function f' + i + '(a, b) { return "str\\"" + a * ' + i + ' >= b ? [1, 2, 3] : {k: v}; }\n';
            var re = /\s*(\d+|[A-Za-z_]\w*|"(?:[^"\\]|\\.)*"|[{}()\[\],;:+\-*\/=<>!?]+)/g, n = 0, m;
            for (var r = 0; r < 4; r++) { re.lastIndex = 0; while ((m = re.exec(text)) !== null) n += m[1].length } n
        """.trimIndent(), runs = 3),
        Case("obfuscated decode", """
            // reCAPTCHA's worker decodes its program like this: UTF-8 into a plain array, base64 through a closure and a char table, XOR with a PRNG closure
            (function () {
              var N = 20000, text = ''; for (var i = 0; i < N; i++) text += String.fromCharCode(32 + (i * 7) % 90) + (i % 97 == 0 ? '\u00e9' : '');
              function utf8(k) { var G = [], S, I = 0, F, R = 63, O = [240, 12, 128], C = ['charCodeAt', 25, 4];
                for (S = 0; S < k.length; S++) F = k[C[0]](S), F < O[2] ? G[I++] = F : (F < 2048 ? G[I++] = F >> 6 | 192 : ((F & 64512) == 55296 && S + 1 < k.length && (k[C[0]](S + 1) & 64512) == 56320 ? (F = 65536 + ((F & 1023) << 10) + (k[C[0]](++S) & 1023), G[I++] = F >> 18 | O[0], G[I++] = F >> O[1] & R | O[2]) : G[I++] = F >> O[1] | 224, G[I++] = F >> 6 & R | O[2]), G[I++] = F & R | O[2]);
                return G }
              var alpha = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/=', Bn = {}; for (var i = 0; i < alpha.length; i++) Bn[alpha.charAt(i)] = i;
              function b64enc(b) { var out = ''; for (var i = 0; i < b.length; i += 3) { var a = b[i], c = b[i + 1] || 0, d = b[i + 2] || 0; out += alpha.charAt(a >> 2) + alpha.charAt((a & 3) << 4 | c >> 4) + alpha.charAt((c & 15) << 2 | d >> 6) + alpha.charAt(d & 63) } return out }
              function b64dec(S) { var I = 0, out = [], N = function (d, x, K) { for (; I < S.length;) { if (K = (x = S.charAt(I++), Bn[x]), K != null) return K; if (!Bn.hasOwnProperty(x)) throw Error('bad ' + x) } return d }, F, C, Z, O, G = [64, 6, 0], J = 0;
                for (;;) { F = (C = N(-1), Z = N(G[2]), O = N(G[2]), N(G[2])); if (C == -1) break; out[J++] = C << 2 | Z >> 4; if (O != 64) out[J++] = (Z & 15) << 4 | O >> 2 } return out }
              function prng(seed) { var s = seed | 0; return function () { s = (s * 1103515245 + 12345) & 0x7fffffff; return s >> 16 & 255 } }
              function decrypt(F, seed) { var O = prng(seed), I = ''; for (var G = 0; G < F.length; G++) I += String.fromCharCode(F.charCodeAt(G) ^ O()); return I }
              var t = 0; for (var r = 0; r < 3; r++) { var b = utf8(text); t += b.length; var e = b64enc(b); t += b64dec(e).length; t += decrypt(text, 7).length } return t })()
        """.trimIndent()),
        Case("obfuscated dispatch", """
            // the shape of reCAPTCHA's functions: dozens of parameters of which few are passed, constant tables made on every call, bit tests on a selector, calls through arrays of functions
            (function () {
              var W = [];
              function f0(p, R, k, S, F, O, I, G, Z, C, a, E, h, U, N, f, d, x, K, D, T, J, M, g, v, m, Y, V, t, B) { if (B = [0, 'S', 3], (p >> 1 & 7) == 2 && (S && !k.n && (k.n = R), k.m = S), (p | 48) == p) { for (D = (C = [1, 255, 4], J = []), K = 0; K < O.length; K++) J[K] = O[K] ^ C[1]; return J.length } return p & 15 }
              function f1(p, R, k, S, F, O, I, G, Z, C, a, E, h, U, N, f, d, x, K, D, T, J, M, g, v, m, Y, V, t, B) { return (p + 3 & 29) < p && W[0](p ^ 48, R, k, S, F, [1, 2, 3, 4]) || (p >> 2 & 3) }
              W[0] = f0; W[1] = f1;
              var t = 0, k = { n: 0, m: 0 }; for (var i = 0; i < 60000; i++) { t += W[i & 1](i, 1, k, i & 3, 0, [i, 2, 3]) | 0 } return t })()
        """.trimIndent()),
        Case("compile synthetic", "COMPILE"),
        Case("compile bundle", "BUNDLE", runs = 3),
    )

    @JvmStatic fun main(args: Array<String>) {
        if (args.getOrNull(0) == "--compare") { compare(args[1], args[2]); return }
        if (args.getOrNull(0) == "--file") { runFile(args[1], args.getOrNull(2)?.toIntOrNull() ?: 5); return }
        val outIdx = args.indexOf("--out"); val outFile = if (outIdx >= 0) args[outIdx + 1] else null
        val filter = args.firstOrNull { !it.startsWith("--") && (outIdx < 0 || args.indexOf(it) != outIdx + 1) }
        val mx = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        // a large script made of many small functions, to time parsing and compiling
        val big = buildString { for (i in 0 until 1500) append("function f$i(a, b) { var x = a + b * $i; if (x > 10 && a !== b) { return [x, 'k$i', { p: a, q: b }].length } for (var j = 0; j < 3; j++) x += j; return x >> 1 }\n") }
        val bundle = loadBundle()
        val lines = ArrayList<String>()
        val t = Thread(null, {
            for (c in cases) {
                if (filter != null && !c.name.contains(filter)) continue
                if (c.src == "BUNDLE" && bundle == null) { println("%-22s skipped (no snapshot)".format(c.name)); continue }
                var best = Long.MAX_VALUE; var bytes = 0L
                val r = Realm(); JsShell.installConsole(r) { }
                if (c.dom != null) DomBindings.install(r, Html.parse(c.dom))
                for (i in 0 until c.runs) {
                    val src = when (c.src) { "COMPILE" -> "(function () {" + big + "})"; "BUNDLE" -> "(function () {" + bundle + "\n})"; else -> c.src }
                    val a0 = mx.getThreadAllocatedBytes(Thread.currentThread().id); val t0 = System.nanoTime()
                    // compiling: a fresh realm each time, so nothing is shared
                    if (c.src == "COMPILE" || c.src == "BUNDLE") Realm().runScript(src + "\n;" + i) else r.runScript(src)
                    val ms = (System.nanoTime() - t0) / 1_000_000
                    if (ms < best) { best = ms; bytes = mx.getThreadAllocatedBytes(Thread.currentThread().id) - a0 }
                }
                println("%-22s %6d ms  %7.1f MB".format(c.name, best, bytes / 1048576.0))
                lines.add("${c.name}\t$best\t%.1f".format(bytes / 1048576.0))
            }
        }, "bench", 512L * 1024 * 1024)
        t.start(); t.join()
        if (outFile != null) File(outFile).writeText(lines.joinToString("\n") + "\n")
    }

    /** `JsBench --file x.js [runs]`: one script, several runs in one realm, best and every time (for working on a hot loop). */
    private fun runFile(path: String, runs: Int) {
        val src = File(path).readText()
        val t = Thread(null, {
            val r = Realm(); JsShell.installConsole(r) { println(it) }
            val times = ArrayList<Long>()
            for (i in 0 until runs) { val t0 = System.nanoTime(); val v = r.runScript(src); times.add((System.nanoTime() - t0) / 1_000_000); if (i == 0) println("result: $v") }
            println("ms per run: $times  best ${times.min()}")
        }, "bench", 512L * 1024 * 1024)
        t.start(); t.join()
    }

    /** The three largest scripts of a snapshot, joined: real minified code, with the pages' own mix of constructs. */
    private fun loadBundle(): String? {
        val dir = File(System.getenv("JSBENCH_SNAP") ?: "/tmp/claude-0/snap/bbc")
        if (!dir.isDirectory) return null
        val js = dir.listFiles { f -> f.name.endsWith(".meta") }!!.filter { m -> val l = m.readLines(); l.drop(2).any { it.startsWith("Content-Type\t", true) && it.contains("javascript") } }
            .map { File(dir, it.name.removeSuffix(".meta") + ".body") }.filter { it.exists() }.sortedByDescending { it.length() }.take(3)
        if (js.isEmpty()) return null
        return js.joinToString("\n;\n") { it.readText() }
    }

    private fun compare(a: String, b: String) {
        fun load(f: String) = File(f).readLines().filter { it.isNotBlank() }.associate { l -> val p = l.split('\t'); p[0] to (p[1].toDouble() to p[2].toDouble()) }
        val x = load(a); val y = load(b)
        println("%-22s %9s %9s %7s   %9s %9s %7s".format("case", "ms before", "ms after", "ratio", "MB before", "MB after", "ratio"))
        var gm = 0.0; var n = 0
        for ((k, v) in x) { val w = y[k] ?: continue
            val r = w.first / maxOf(v.first, 1.0); gm += Math.log(r); n++
            println("%-22s %9.0f %9.0f %7.2f   %9.1f %9.1f %7.2f".format(k, v.first, w.first, r, v.second, w.second, w.second / maxOf(v.second, 0.1))) }
        if (n > 0) println("geometric mean time ratio %.2f (%.2fx faster)".format(Math.exp(gm / n), 1 / Math.exp(gm / n)))
    }
}
