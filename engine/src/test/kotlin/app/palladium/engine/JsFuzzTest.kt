package app.palladium.engine

import app.palladium.engine.js.JsShell
import app.palladium.engine.js.Realm
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Randomised differential test for property storage, inline caches and number/string fast paths: small programs over a few objects and
 * prototypes (adds, deletes, defineProperty with random attributes and accessors, freeze/seal/preventExtensions, setPrototypeOf, method
 * calls, key listings, integer and double arithmetic, string building) run in rounds, so each site is hot before a later round changes the
 * shape, prototype or attributes under it. Every program's output is compared with Node's (skipped when `node` is not installed); run the
 * suite with -Pnoshapes to compare the same programs on the reference paths.
 */
class JsFuzzTest {
    private val keys = listOf("a", "b", "c", "d", "m", "n", "x1", "length", "constructor", "toString", "__proto__x")
    private val nums = listOf("0", "1", "-1", "2", "7", "255", "1.5", "-0", "2147483647", "2147483648", "4294967295", "9007199254740991", "0.1", "NaN", "Infinity", "1e21", "-2147483649")
    private val strs = listOf("''", "'a'", "'b1'", "'xyz'", "'12'", "'-'")

    private fun program(seed: Int): String {
        val r = Random(seed)
        fun key() = keys[r.nextInt(keys.size)]
        fun obj() = "o" + r.nextInt(4)
        fun proto() = "p" + r.nextInt(3)
        fun num() = nums[r.nextInt(nums.size)]
        fun value(): String = when (r.nextInt(9)) {
            0, 1 -> num(); 2 -> strs[r.nextInt(strs.size)]; 3 -> "null"; 4 -> "undefined"; 5 -> "true"
            6 -> "function () { return this === undefined ? 'U' : (this === globalThis ? 'G' : typeof this) + ${r.nextInt(5)} }"
            7 -> "[1, 2, ${r.nextInt(9)}]"
            else -> "{ k: ${r.nextInt(9)} }"
        }
        fun expr(): String = when (r.nextInt(8)) {
            0 -> "${obj()}.${key()}"; 1 -> "${obj()}['${key()}']"; 2 -> "(${obj()}.${key()} + ${num()})"; 3 -> "(${obj()}.${key()} | 0)"
            4 -> "(${obj()}.${key()} + '' + ${obj()}.${key()})"; 5 -> "typeof ${obj()}.${key()}"; 6 -> "${key().let { "'$it'" }} in ${obj()}"; else -> "${obj()}.hasOwnProperty('${key()}')"
        }
        fun attrs() = "writable: ${r.nextBoolean()}, enumerable: ${r.nextBoolean()}, configurable: ${r.nextBoolean()}"
        fun mutation(): String = when (r.nextInt(16)) {
            0, 1 -> "${obj()}.${key()} = ${value()}"
            2 -> "${proto()}.${key()} = ${value()}"
            3 -> "delete ${obj()}.${key()}"
            4 -> "delete ${proto()}.${key()}"
            5 -> "Object.defineProperty(${obj()}, '${key()}', { value: ${value()}, ${attrs()} })"
            6 -> "Object.defineProperty(${proto()}, '${key()}', { value: ${value()}, ${attrs()} })"
            7 -> "Object.defineProperty(${if (r.nextBoolean()) obj() else proto()}, '${key()}', { get: function () { return 'g' + ${r.nextInt(9)} }, set: function (v) { log('set ' + v) }, enumerable: ${r.nextBoolean()}, configurable: true })"
            8 -> "Object.setPrototypeOf(${obj()}, ${if (r.nextInt(5) == 0) "null" else proto()})"
            9 -> "Object.setPrototypeOf(${proto()}, ${if (r.nextInt(3) == 0) "null" else "Object.prototype"})"
            10 -> listOf("Object.freeze", "Object.seal", "Object.preventExtensions").random(r) + "(${if (r.nextInt(4) == 0) proto() else obj()})"
            11 -> "${obj()}.${key()} += ${num()}"
            12 -> "${obj()}['${key()}'] = ${obj()}.${key()}"
            13 -> "${obj()}.${key()}++"
            else -> "${obj()} = { ${key()}: ${r.nextInt(9)}, ${key()}: ${value()}, ${key()}: ${num()} }"
        }
        fun probe(): String = when (r.nextInt(12)) {
            0, 1, 2 -> "log(${expr()})"
            3 -> "log(Object.keys(${obj()}).join())"
            4 -> "{ var ks = []; for (var k in ${obj()}) ks.push(k); log(ks.join()) }"
            5 -> "log(JSON.stringify(${obj()}))"
            6 -> "log(typeof ${obj()}.${key()} === 'function' ? ${obj()}.${key()}() : 'nofn')"
            7 -> "log(Reflect.ownKeys(${obj()}).length + ':' + Object.getOwnPropertyNames(${proto()}).length)"
            8 -> "log(Object.isFrozen(${obj()}) + ',' + Object.isSealed(${obj()}) + ',' + Object.isExtensible(${obj()}))"
            9 -> "log(${num()} + ${num()}, ${num()} * ${num()}, ${num()} % ${num()}, ${num()} >>> 0, ${num()} << 3, ${num()} / ${num()})"
            10 -> "{ var s = ''; for (var q = 0; q < 5; q++) s += ${obj()}.${key()}; log(s, s.length) }"
            else -> "log(JSON.stringify(Object.getOwnPropertyDescriptor(${obj()}, '${key()}')))"
        }
        val sb = StringBuilder()
        if (r.nextInt(3) == 0) sb.append("'use strict';\n")
        sb.append("var out = []; function log() { out.push(Array.prototype.map.call(arguments, function (v) { return typeof v === 'number' && Object.is(v, -0) ? '-0' : typeof v === 'function' ? 'fn' : String(v) }).join(' ')) }\n")
        sb.append("var p0 = {}, p1 = Object.create(p0), p2 = { z: 1 };\n")
        sb.append("var o0 = Object.create(p0), o1 = Object.create(p1), o2 = { a: 1, b: 2 }, o3 = Object.create(p2);\n")
        val rounds = 5 + r.nextInt(4)
        sb.append("for (var round = 0; round < $rounds; round++) {\n")
        val nStmts = 6 + r.nextInt(8)
        for (i in 0 until nStmts) {
            val body = if (r.nextInt(3) == 0) mutation() else probe()
            // a mutation runs only in one round, so the sites around it are hot before and after it
            val guarded = if (body.startsWith("log") || body.startsWith("{")) body else "if (round == ${1 + r.nextInt(rounds - 1)}) $body"
            sb.append("  try { $guarded } catch (e) { log('threw', e && e.constructor && e.constructor.name) }\n")
        }
        sb.append("}\n")
        return sb.toString()
    }

    private fun runEngine(src: String): String {
        var res = ""; var failure: Throwable? = null
        val t = Thread(null, {
            try {
                val r = Realm(); JsShell.installConsole(r) { }
                res = r.evalScript(src + "out.join('\\n')") as? String ?: "NOT A STRING"

            } catch (e: Throwable) { failure = e }
        }, "fuzz", 64L * 1024 * 1024)
        t.start(); t.join()
        failure?.let { return "ENGINE FAILURE $it" }
        return res
    }

    private fun nodeAvailable() = try { ProcessBuilder("node", "--version").redirectErrorStream(true).start().waitFor(5, TimeUnit.SECONDS) } catch (e: Exception) { false }

    private fun runNode(src: String, dir: File, seed: Int): String? {
        val f = File(dir, "p$seed.js"); f.writeText(src + "console.log(out.join('\\n'))")
        val p = ProcessBuilder("node", f.path).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        if (!p.waitFor(30, TimeUnit.SECONDS)) { p.destroyForcibly(); return null }
        return out.trimEnd('\n')
    }

    @Test fun randomProgramsMatchNode() {
        if (!nodeAvailable()) return
        val dir = File(System.getProperty("java.io.tmpdir"), "palladium-fuzz").also { it.mkdirs() }
        val n = (System.getProperty("palladium.fuzz.programs") ?: "120").toInt()
        val base = (System.getProperty("palladium.fuzz.seed") ?: "1000").toInt()
        val bad = ArrayList<String>()
        for (seed in base until base + n) {
            val src = program(seed)
            val mine = runEngine(src).trimEnd('\n')
            val want = runNode(src, dir, seed) ?: continue
            if (mine != want) {
                val a = mine.lines(); val b = want.lines()
                val i = (0 until maxOf(a.size, b.size)).first { a.getOrNull(it) != b.getOrNull(it) }
                bad.add("seed $seed line $i: engine '${a.getOrNull(i)}' node '${b.getOrNull(i)}'")
                File(dir, "bad$seed.js").writeText(src)
            }
        }
        if (bad.isNotEmpty()) fail("${bad.size} of $n programs differ from Node (programs saved in ${dir.path}):\n" + bad.take(10).joinToString("\n"))
        assertTrue(true)
    }
}
