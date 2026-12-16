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

    /** Control flow and integer semantics against what Node 22 printed for the same cases (control.expected), line by line. */
    @Test fun controlFlowAndIntegersMatchNode() = matchesNode("control")
    @Test fun completionsIteratorsOrderAndNumbersMatchNode() = matchesNode("control2")

    /** Number-to-string, rounding methods and number parsing against Node 22: the digits must not depend on the JVM's Double.toString. */
    @Test fun numberFormattingAndParsingMatchNode() = matchesNode("numbers")

    /** Key order, attributes, accessors, prototype changes after warm-up, freeze/seal, Proxy, calls, arguments, numbers, strings and arrays against Node 22 (props.expected). */
    @Test fun propertiesCallsNumbersStringsArraysMatchNode() = matchesNode("props")

    /** Every way an attribute, a property's kind or its presence can change under warm caches (attributes live in the shape) against Node 22 (attrs.expected). */
    @Test fun attributeTransitionsMatchNode() = matchesNode("attrs")

    /** eval / Function scoping (var hoisting out of eval, closures made by nested eval, this/arguments/new.target in eval, indirect and strict eval, Annex B functions, shadowed eval) against Node 22 (eval.expected). */
    @Test fun evalAndFunctionScopingMatchNode() = matchesNode("eval")

    /** V8's error texts for TypeError / RangeError / SyntaxError / ReferenceError, JSON.parse and RegExp errors against Node 22 (errors.expected). */
    @Test fun errorMessagesMatchNode() = matchesNode("errors")

    /** The fused and specialised interpreter ops (integer-constant operators, bit operators, constant array literals, constant indexes, runs of parameters) against Node 22 (fusion.expected). */
    @Test fun fusedOpsMatchNode() = matchesNode("fusion")

    /** Compile-time folding of literal-only expressions and of effectively constant variables against Node 22 (constfold.expected), including every case that must not fold. */
    @Test fun constantFoldingMatchesNode() = matchesNode("constfold")

    private fun matchesNode(name: String) {
        val got = runScript(resource("$name.js"))
        val want = resource("$name.expected").trimEnd().lines()
        val diffs = ArrayList<String>()
        for (i in 0 until maxOf(got.size, want.size)) if (got.getOrNull(i) != want.getOrNull(i)) diffs.add("got:  ${got.getOrNull(i)}\nwant: ${want.getOrNull(i)}")
        if (diffs.isNotEmpty()) fail("$name.js differs from Node in ${diffs.size} lines:\n" + diffs.take(40).joinToString("\n"))
    }

    @Test fun evalReturnsCompletionValue() {
        val r = Realm()
        assertTrue(r.evalScript("1 + 2") == 3.0)
    }

    /** `break` in a switch leaves the switch, also inside a loop (it used to leave the loop: Mustache's nestTokens stopped after its first section). */
    @Test fun breakInSwitchInsideLoopLeavesOnlyTheSwitch() {
        val out = runScript("""
            var o = []; for (var i = 0; i < 4; i++) { switch (i) { case 0: case 1: o.push('a'); break; case 2: o.push('b'); break; default: o.push('d'); } o.push(i); }
            var w = []; var n = 0; while (n < 3) { n++; switch (n) { case 1: w.push('one'); break; default: w.push('x'); } }
            var l = []; outer: for (var j = 0; j < 3; j++) { for (var k = 0; k < 3; k++) { switch (k) { case 1: continue outer; case 0: l.push(j + ':' + k); break; } } }
            var b = []; for (var m = 0; m < 3; m++) { blk: { if (m == 1) break blk; b.push(m); } b.push('e'); }
            var u = []; for (var q = 0; q < 5; q++) { switch (q) { case 3: break; default: u.push(q); } if (q == 3) break; }
            console.log(o.join() + '|' + w.join() + '|' + l.join() + '|' + b.join() + '|' + u.join());
        """.trimIndent())
        assertTrue(out.contains("a,0,a,1,b,2,d,3|one,x,x|0:0,1:0,2:0|0,e,e,2,e|0,1,2"), out.toString())
    }
}
