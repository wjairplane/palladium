package app.palladium.desktop

import app.palladium.engine.js.*
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runs the official ECMAScript conformance suite (tc39/test262, cloned outside the repo) against the engine. See NOTES-test262.md.
 *
 * Driver: `Test262 --root /home/user/test262 [--jobs 4] [--timeout 10000] [--out results.tsv] [--summary summary.md]
 *          [--sample N (every Nth test by path hash, for CI)] [--expect expectations.txt] [--write-expect expectations.txt] [--list-skips] [path-prefix ...]`
 * Paths are relative to `<root>/test` (a directory or a file). Each job is a child JVM (`--worker`) that reads test paths on stdin and
 * answers one result line per test, so a hung or crashed test costs one restart, not the run. Every test runs in a fresh realm,
 * in non-strict and strict mode unless its flags say otherwise.
 */
object Test262 {
    // ------------------------------------------------------------------ what is skipped (clearly out of scope for now)
    val SKIP_FEATURES = setOf(
        "SharedArrayBuffer", "Atomics", "Atomics.waitAsync", "Temporal", "ShadowRealm", "decorators", "IsHTMLDDA",
        "tail-call-optimization", "host-gc-required", "source-phase-imports", "source-phase-imports-module-source", "import-defer",
        "json-modules", "explicit-resource-management", "Intl.DurationFormat", "Intl.Locale-info", "Intl-enumeration", "Intl.NumberFormat-v3",
        "Intl.DateTimeFormat-extend-timezone-name", "Intl.DateTimeFormat-formatRange", "Intl.DateTimeFormat-dayPeriod",
        "Intl.DisplayNames", "Intl.ListFormat", "Intl.Segmenter", "Intl.RelativeTimeFormat", "Intl.PluralRules", "Intl.Locale",
        "Intl.DateTimeFormat-fractionalSecondDigits", "Intl.DateTimeFormat-quarter", "Intl.Era-monthcode", "immutable-arraybuffer",
        "canonical-tz", "legacy-regexp", "FinalizationRegistry.prototype.cleanupSome", "cleanupSome", "uncaught-exception-handling",
        // proposals below stage 4 (not in ES2025/2026): not implemented on purpose
        "await-dictionary", "joint-iteration", "iterator-chunking", "iterator-includes", "iterator-join", "Iterator.prototype.join", "error-stack-accessor",
    )
    val SKIP_FLAGS = setOf("CanBlockIsFalse", "CanBlockIsTrue")
    val SKIP_DIRS = listOf("intl402/", "staging/", "built-ins/Temporal/", "built-ins/ShadowRealm/", "built-ins/Atomics/", "built-ins/SharedArrayBuffer/",
        "harness/", "language/import/", "language/module-code/source-phase-import", "annexB/built-ins/RegExp/legacy-accessors/")

    class Meta(val includes: List<String>, val flags: Set<String>, val features: Set<String>, val negPhase: String?, val negType: String?, val raw: String)

    fun parseMeta(src: String): Meta {
        val a = src.indexOf("/*---"); val b = src.indexOf("---*/")
        val body = if (a >= 0 && b > a) src.substring(a + 5, b) else ""
        fun list(key: String): List<String> {
            val lines = body.lines()
            val i = lines.indexOfFirst { it.startsWith("$key:") }
            if (i < 0) return emptyList()
            val rest = lines[i].substring(key.length + 1).trim()
            if (rest.startsWith("[")) {
                // may continue over lines until the closing bracket
                var t = rest; var j = i
                while (!t.contains("]") && j + 1 < lines.size) { j++; t += " " + lines[j].trim() }
                return t.substringAfter("[").substringBefore("]").split(",").map { it.trim() }.filter { it.isNotEmpty() }
            }
            if (rest.isNotEmpty()) return listOf(rest)
            val out = ArrayList<String>(); var j = i + 1
            while (j < lines.size && (lines[j].trimStart().startsWith("-") )) { out.add(lines[j].trim().removePrefix("-").trim()); j++ }
            return out
        }
        var phase: String? = null; var type: String? = null
        val lines = body.lines(); val ni = lines.indexOfFirst { it.startsWith("negative:") }
        if (ni >= 0) {
            var j = ni + 1
            while (j < lines.size && lines[j].startsWith(" ")) {
                val l = lines[j].trim()
                if (l.startsWith("phase:")) phase = l.substringAfter(":").trim()
                if (l.startsWith("type:")) type = l.substringAfter(":").trim()
                j++
            }
        }
        return Meta(list("includes"), list("flags").toSet(), list("features").toSet(), phase, type, body)
    }

    fun skipReason(rel: String, m: Meta): String? {
        for (d in SKIP_DIRS) if (rel.startsWith(d)) return "dir " + d
        for (f in m.features) if (f in SKIP_FEATURES) return "feature $f"
        for (f in m.flags) if (f in SKIP_FLAGS) return "flag $f"
        return null
    }

    fun collect(root: File, prefixes: List<String>): List<String> {
        val testDir = File(root, "test")
        val out = ArrayList<String>()
        val starts = if (prefixes.isEmpty()) listOf("") else prefixes
        for (p in starts) {
            val f = File(testDir, p)
            if (f.isFile) { out.add(p); continue }
            f.walkTopDown().filter { it.isFile && it.name.endsWith(".js") && !it.name.contains("_FIXTURE") }.forEach { out.add(it.relativeTo(testDir).path.replace(File.separatorChar, '/')) }
        }
        out.sort()
        return out
    }

    // ------------------------------------------------------------------ driver
    class Result(val path: String, val status: String, val msg: String)

    @JvmStatic fun main(args: Array<String>) {
        if (args.isNotEmpty() && args[0] == "--worker") { worker(args[1], args[2].toLong()); return }
        var root = "/home/user/test262"; var jobs = 4; var timeout = 10_000L
        var out: String? = null; var summary: String? = null; var expect: String? = null; var writeExpect: String? = null; var listSkips = false; var sample = 1
        val prefixes = ArrayList<String>()
        var i = 0
        while (i < args.size) {
            when (args[i]) {
                "--root" -> root = args[++i]; "--jobs" -> jobs = args[++i].toInt(); "--timeout" -> timeout = args[++i].toLong()
                "--out" -> out = args[++i]; "--summary" -> summary = args[++i]; "--expect" -> expect = args[++i]
                "--write-expect" -> writeExpect = args[++i]; "--sample" -> sample = args[++i].toInt(); "--list-skips" -> listSkips = true
                else -> prefixes.add(args[i])
            }
            i++
        }
        val rootF = File(root)
        val all = collect(rootF, prefixes).filter { sample <= 1 || (it.hashCode() and 0x7fffffff) % sample == 0 }
        val todo = ArrayList<String>(); val skipped = ArrayList<Result>()
        for (p in all) {
            val r = skipReason(p, parseMeta(File(rootF, "test/$p").readText()))
            if (r != null) skipped.add(Result(p, "skip", r)) else todo.add(p)
        }
        System.err.println("test262: ${all.size} tests, ${skipped.size} skipped, ${todo.size} to run, $jobs jobs, timeout $timeout ms")
        val results = java.util.Collections.synchronizedList(ArrayList<Result>())
        val queue = LinkedBlockingQueue(todo)
        val done = AtomicInteger(); val started = System.nanoTime()
        val threads = (0 until jobs).map { t ->
            Thread {
                var child: Child? = null
                while (true) {
                    val p = queue.poll() ?: break
                    if (child == null) child = Child(root, timeout)
                    val r = child.run(p)
                    results.add(r)
                    if (r.status == "timeout" && r.msg.startsWith("hard") || r.status == "crash" && !child.alive) { child.close(); child = null }
                    val n = done.incrementAndGet()
                    if (n % 2000 == 0) System.err.println("  $n/${todo.size} (${(System.nanoTime() - started) / 1_000_000_000} s)")
                }
                child?.close()
            }.also { it.start() }
        }
        threads.forEach { it.join() }
        val all2 = (results + skipped).sortedBy { it.path }
        System.err.println("done in ${(System.nanoTime() - started) / 1_000_000_000} s")
        if (out != null) File(out).writeText(all2.joinToString("\n") { "${it.status}\t${it.path}\t${it.msg}" } + "\n")
        val sum = summarize(all2)
        println(sum)
        if (summary != null) File(summary).writeText(sum)
        if (listSkips) println(skipped.groupBy { it.msg }.map { "${it.key}: ${it.value.size}" }.sorted().joinToString("\n"))
        val failing = all2.filter { it.status != "pass" && it.status != "skip" }.map { it.path }.toSortedSet()
        if (writeExpect != null) File(writeExpect).writeText(failing.joinToString("\n") + "\n")
        if (expect != null) {
            val exp = File(expect).readLines().filter { it.isNotBlank() }.toSet()
            val ran = all2.filter { it.status != "skip" }.map { it.path }.toSet()
            // results that depend on the JDK's Unicode tables (JDK 17 in CI has Unicode 13, JDK 21 has 15) are not compared
            val unicodeDependent = Regex("property-escapes/generated|language/identifiers/(start|part)-unicode|unicode_full_case|Script_Extensions")
            val regress = failing.filter { it !in exp && !unicodeDependent.containsMatchIn(it) }
            val fixed = exp.filter { it in ran && it !in failing }
            println("regressions: ${regress.size}, newly passing: ${fixed.size}")
            regress.take(50).forEach { println("  REGRESSION $it  " + all2.first { r -> r.path == it }.msg) }
            if (regress.isNotEmpty()) System.exit(1)
        }
    }

    /** Pass rate per directory: two levels under `built-ins`, `language`, `annexB` (e.g. built-ins/Array), plus one-level totals. */
    fun summarize(rs: List<Result>): String {
        val sb = StringBuilder()
        fun key(p: String, depth: Int) = p.split('/').let { it.take(minOf(depth, it.size - 1)).joinToString("/") }
        fun row(name: String, l: List<Result>) {
            val run = l.count { it.status != "skip" }; val pass = l.count { it.status == "pass" }
            if (run == 0) return
            sb.append(String.format("%-50s %6d / %-6d %5.1f%%\n", name, pass, run, 100.0 * pass / run))
        }
        val ran = rs.filter { it.status != "skip" }
        sb.append("Skipped: ${rs.size - ran.size}\n")
        row("TOTAL", rs)
        for (d in listOf(1)) rs.groupBy { key(it.path, d) }.toSortedMap().forEach { (k, v) -> row(k, v) }
        sb.append("\n")
        rs.groupBy { key(it.path, 2) }.toSortedMap().forEach { (k, v) -> row(k, v) }
        val st = rs.groupBy { it.status }.mapValues { it.value.size }
        sb.append("\nstatuses: " + st.toSortedMap().entries.joinToString(", ") { "${it.key}=${it.value}" } + "\n")
        return sb.toString()
    }

    class Child(root: String, private val timeout: Long) {
        private val proc: Process
        private val lines = LinkedBlockingQueue<String>()
        private val w: java.io.Writer
        val alive get() = proc.isAlive
        init {
            val java = ProcessHandle.current().info().command().orElse("java")
            val cmd = listOf(java, "-Xmx1g", "-Xss16m", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=4", "-cp", System.getProperty("java.class.path"),
                "app.palladium.desktop.Test262", "--worker", root, timeout.toString())
            proc = ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD).start()
            w = proc.outputStream.bufferedWriter()
            val rd = BufferedReader(InputStreamReader(proc.inputStream, Charsets.UTF_8))
            Thread { try { while (true) { val l = rd.readLine() ?: break; lines.add(l) } } catch (e: Exception) {}; lines.add("\u0000EOF") }.also { it.isDaemon = true; it.start() }
        }
        fun run(path: String): Result {
            try { w.write(path + "\n"); w.flush() } catch (e: Exception) { return Result(path, "crash", "worker gone") }
            while (true) {
                val l = lines.poll(timeout * 2 + 10_000, TimeUnit.MILLISECONDS)
                if (l == null) { proc.destroyForcibly(); return Result(path, "timeout", "hard timeout (no answer)") }
                if (l == "\u0000EOF") return Result(path, "crash", "worker died")
                if (l.startsWith("@@\t")) {
                    val parts = l.split('\t', limit = 4)
                    if (parts[1] == path) return Result(path, parts[2], parts.getOrElse(3) { "" })
                }
            }
        }
        fun close() { try { w.close() } catch (e: Exception) {}; proc.destroyForcibly() }
    }

    // ------------------------------------------------------------------ worker
    private val harnessCache = HashMap<String, String>()
    private fun harness(root: String, name: String) = harnessCache.getOrPut(name) { File(root, "harness/$name").readText() }

    private fun oneLine(s: String) = s.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ').take(300)

    fun worker(root: String, timeoutMs: Long) {
        val realOut = java.io.PrintStream(java.io.FileOutputStream(java.io.FileDescriptor.out), true, "UTF-8")
        System.setOut(System.err)
        val rd = BufferedReader(InputStreamReader(System.`in`, Charsets.UTF_8))
        val t = Thread(null, {
            while (true) {
                val path = rd.readLine() ?: break
                val res = try { runTest(root, path, timeoutMs) } catch (e: Throwable) { "crash\t" + oneLine("$e @ " + (e.stackTrace.firstOrNull() ?: "")) }
                realOut.println("@@\t$path\t$res")
            }
        }, "t262", 1024L * 1024 * 1024)
        t.start(); t.join()
    }

    private fun errName(r: Realm?, v: Any?): String {
        if (v is JSObject) {
            try {
                val c = v.get("constructor")
                if (c is JSObject) { val n = c.get("name"); if (n is String && n.isNotEmpty()) return n }
                val n = v.get("name"); if (n is String) return n
            } catch (e: Throwable) {}
        }
        return "non-error"
    }
    private fun describe(v: Any?): String = try {
        if (v is JSObject) {
            val m = v.get("message"); val n = errName(null, v)
            var s = n + ": " + (if (m is String) m else JS.toStringSafe(m))
            val st = v.get("stack"); if (st is String) { val ln = st.lines().firstOrNull { it.trimStart().startsWith("at ") }; if (ln != null) s += " " + ln.trim() }
            s
        } else "threw " + JS.toStringSafe(v)
    } catch (e: Throwable) { "threw (unprintable)" }

    private class Env(val prints: ArrayList<String>, val timeoutMs: Long, val baseUrl: String) {
        val errors = ArrayList<Any?>()
        fun newRealm(): Realm {
            val r = Realm()
            r.errorReporter = { errors.add(it) }
            r.setBudget(timeoutMs)
            SyncModuleLoader(r) { u -> try { File(java.net.URI(u)).readText() } catch (e: Exception) { null } }
            r.method(r.global, "print", 1) { _, a, _ -> prints.add(a.joinToString(" ") { JS.toStringSafe(it) }); Undefined }
            install262(r)
            return r
        }
        fun install262(r: Realm) {
            val o = JSObject(r.objectProto)
            r.global.defineData("\$262", o, PWC)
            o.defineData("global", r.global, PWC)
            r.method(o, "gc", 0) { _, _, _ -> Undefined }
            r.method(o, "evalScript", 1) { _, a, _ -> r.evalScript(JS.toStringSafe(a.getOrNull(0)), baseUrl) }
            r.method(o, "detachArrayBuffer", 1) { _, a, _ ->
                val b = a.getOrNull(0) as? JSArrayBuffer ?: throw r.typeError("not an ArrayBuffer")
                b.data = ByteArray(0); b.detached = true; JSNull
            }
            r.method(o, "createRealm", 0) { _, _, _ -> newRealm().global.get("\$262") }
        }
    }

    /** Result is "pass", or "fail\tmessage" / "timeout\tmessage" / "crash\tmessage". */
    fun runTest(root: String, rel: String, timeoutMs: Long): String {
        val file = File(root, "test/$rel")
        val src = file.readText()
        val m = parseMeta(src)
        val isModule = "module" in m.flags
        val modes: List<Boolean> = when {
            isModule || "raw" in m.flags || "noStrict" in m.flags -> listOf(false)
            "onlyStrict" in m.flags -> listOf(true)
            else -> listOf(false, true)
        }
        for (strict in modes) {
            val r = runOne(root, file, src, m, strict, isModule, timeoutMs)
            if (r != "pass") return if (modes.size > 1) r.substringBefore('\t') + "\t" + (if (strict) "[strict] " else "[sloppy] ") + r.substringAfter('\t') else r
        }
        return "pass"
    }

    private fun runOne(root: String, file: File, src: String, m: Meta, strict: Boolean, isModule: Boolean, timeoutMs: Long): String {
        val prints = ArrayList<String>()
        val env = Env(prints, timeoutMs, file.absoluteFile.toURI().toString())
        val raw = "raw" in m.flags
        val async = "async" in m.flags
        val negType = m.negType
        val negPhase = m.negPhase
        val prev = Realm.currentOrNull()
        var stage = 0
        try {
            val realm = env.newRealm()
            var thrown: Any? = null; var threw = false
            try {
                if (!raw) {
                    val inc = ArrayList<String>(); inc.add("assert.js"); inc.add("sta.js")
                    if (async) inc.add("doneprintHandle.js")
                    inc.addAll(m.includes)
                    val text = inc.joinToString("\n") { harness(root, it) }
                    if (isModule) realm.evalScript(text, "harness") else Unit
                    if (!isModule) {
                        // harness and test are one script, as the official harness builds them
                        val full = (if (strict) "\"use strict\";\n" else "") + text + "\n" + src
                        if (negPhase == "parse") realm.checkScriptSyntax(full, env.baseUrl) else realm.evalScript(full, env.baseUrl)
                    }
                } else if (!isModule) {
                    val full = (if (strict) "\"use strict\";\n" else "") + src
                    if (negPhase == "parse") realm.checkScriptSyntax(full, env.baseUrl) else realm.evalScript(full, env.baseUrl)
                }
                if (isModule) {
                    val loader = realm.modules.host as SyncModuleLoader
                    val rec = loader.load(file.absoluteFile.toURI().toString())
                    stage = 1
                    val p = realm.evaluateModule(rec)
                    stage = 2
                    var settled = false; var rej: Any? = null; var failed = false
                    realm.awaitValue(p, { settled = true }, { settled = true; failed = true; rej = it })
                    realm.runMicrotasks()
                    if (!settled) return "fail\tmodule evaluation never settled"
                    if (failed) throw JSException(rej)
                }
                realm.runMicrotasks()
            } catch (e: JSException) { threw = true; thrown = e.value }
            catch (e: ScriptTerminated) { return "timeout\t" + oneLine(e.message ?: "") }
            catch (e: StackOverflowError) { threw = true; thrown = "StackOverflowError (host)" }
            if (negType != null) {
                if (!threw) return "fail\texpected $negType ($negPhase) but nothing was thrown"
                val n = errName(realm, thrown)
                if (n != negType) return "fail\texpected $negType, got " + oneLine(describe(thrown))
                if (negPhase == "runtime" && stage < 2 && isModule) return "fail\texpected runtime $negType, got it earlier: " + oneLine(describe(thrown))
                if (negPhase == "parse" && isModule && stage != 0) return "fail\texpected parse-phase error, got later"
                return "pass"
            }
            if (threw) return "fail\t" + oneLine(describe(thrown))
            if (env.errors.isNotEmpty()) return "fail\tunreported error: " + oneLine(describe(env.errors[0]))
            if (async) {
                val f = prints.firstOrNull { it.startsWith("Test262:AsyncTestFailure") }
                if (f != null) return "fail\t" + oneLine(f)
                if (prints.none { it == "Test262:AsyncTestComplete" }) return "fail\tasync test never completed"
            }
            return "pass"
        } finally { Realm.leave(prev) }
    }
}
