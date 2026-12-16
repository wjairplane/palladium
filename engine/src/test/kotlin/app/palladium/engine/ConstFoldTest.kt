package app.palladium.engine

import app.palladium.engine.js.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What the compiler folds at compile time (the values themselves are checked against Node in constfold.js; this looks at the bytecode). */
class ConstFoldTest {
    private fun compile(src: String): FunctionCode {
        val prog = Parser(src).parseProgram()
        val an = Analyzer(prog); an.run()
        return Compiler(an, "t.js").compileProgram(prog)
    }
    private fun nested(code: FunctionCode, name: String): FunctionCode? {
        for (k in code.consts) if (k is FunctionCode) { if (k.name == name) return k; nested(k, name)?.let { return it } }
        return null
    }
    private fun fn(src: String, name: String = "f") = assertNotNull(nested(compile(src), name), "function $name not compiled")
    private fun words(c: FunctionCode, vararg ops: Int) = c.code.any { it in ops }

    @Test fun literalTreesBecomeOneConstant() {
        assertEquals(listOf(Op.PUSH_INT, 11, Op.RETURN), fn("function f(){ return 5 + 3 * 2 }").code.toList().take(3))
        assertEquals(listOf(Op.PUSH_INT, 7, Op.RETURN), fn("function f(){ return 893194727 ^ 893194720 }").code.toList().take(3))
        assertEquals(listOf(Op.PUSH_INT, -6, Op.RETURN), fn("function f(){ return ~5 }").code.toList().take(3))
        assertEquals(listOf(Op.PUSH_INT, 1, Op.RETURN), fn("function f(){ return 1 << 32 }").code.toList().take(3))
    }

    @Test fun resultsKeepTheirJsSemantics() {
        val c = fn("function f(){ return [-2147483648, 4294967295, 2147483648 | 0, -1 >>> 0] }")
        val nums = c.consts.filterIsInstance<Double>()
        assertTrue(-2147483648.0 in nums || c.consts.any { it is Array<*> }, "consts: ${c.consts.toList()}")
        // -0 must stay -0 (not PUSH_INT 0), NaN stays NaN
        val z = fn("function f(){ return 0 * -1 }")
        assertEquals(Op.PUSH_CONST, z.code[0]); val d = z.consts[z.code[1]] as Double; assertTrue(d == 0.0 && 1 / d < 0)
        val n = fn("function f(){ return 0 / 0 }")
        assertEquals(Op.PUSH_CONST, n.code[0]); assertTrue((n.consts[n.code[1]] as Double).isNaN())
    }

    @Test fun stringsFoldOnlyWithPlusAndStayShort() {
        assertEquals("a12", fn("function f(){ return 'a' + 1 + 2 }").let { it.consts[it.code[1]] })
        assertEquals("3a", fn("function f(){ return 1 + 2 + 'a' }").let { it.consts[it.code[1]] })
        // "5" - 1 is left to run (string to number coercion is not folded)
        assertTrue(words(fn("function f(){ return '5' - 1 }"), Op.SUB, Op.SUB_I))
        // a result over the limit is not built at compile time
        val long = "'" + "x".repeat(3000) + "' + '" + "y".repeat(3000) + "'"
        assertTrue(words(fn("function f(){ return $long }"), Op.ADD))
    }

    @Test fun functionLiteralLengthFolds() {
        assertEquals(listOf(Op.PUSH_INT, 1, Op.RETURN), fn("function f(){ return (a => a).length }").code.toList().take(3))
        assertEquals(listOf(Op.PUSH_INT, 1, Op.RETURN), fn("function f(){ return (function (a, b = 1, c) {}).length }").code.toList().take(3))
        assertEquals(listOf(Op.PUSH_INT, 3, Op.RETURN), fn("function f(){ return 'abc'.length }").code.toList().take(3))
        // the length of a variable is not known
        assertTrue(words(fn("function f(x){ return x.length }"), Op.GET_LENGTH))
    }

    @Test fun largeConstantsComeFromTheConstantTable() {
        // PUSH_INT of a number outside the shared boxes would allocate a Double on every run
        val c = fn("function f(){ return 893194719 }")
        assertEquals(Op.PUSH_CONST, c.code[0])
        // ... but an operator with such a constant on the right still takes it as an immediate
        val x = fn("function f(a){ return a ^ 893194719 }")
        assertTrue(words(x, Op.BXOR_I)); assertTrue(!words(x, Op.BXOR))
        assertTrue(words(fn("function f(a){ return a[893194719] }"), Op.GET_ELEM_I, Op.GET_ELEM_REG_I))
        assertEquals(Op.PUSH_INT, fn("function f(){ return 1000 }").code[0])
        assertEquals(Op.PUSH_CONST, fn("function f(){ return 1024 }").code[0])
    }

    // ---- effectively constant variables

    private val loadsOfK = intArrayOf(Op.LOAD_SCOPE, Op.LOAD_SCOPE_TDZ, Op.LOAD_REG, Op.LOAD_REG_TDZ, Op.LOAD_REG2, Op.LOAD_GLOBAL)
    private fun readsK(c: FunctionCode) = words(c, *loadsOfK)

    @Test fun anOpaqueConstantIsPropagatedIntoNestedFunctions() {
        val src = """~function(){ function f(x){ return x ^ g; } var k = (a => a).length + 893194719; var g = 893194727 ^ k; var h = ~g; function p(){ return k ^ g ^ h; } }()"""
        val f = fn(src, "f")
        assertTrue(words(f, Op.BXOR_I), "x ^ g becomes an operator with an immediate: ${f.code.toList()}")
        val p = fn(src, "p")
        assertEquals(listOf(Op.PUSH_CONST, p.code[1], Op.RETURN), p.code.toList().take(3), "k ^ g ^ h is one constant")
    }

    @Test fun constLetAndVarAllFoldInFunctions() {
        for (kw in listOf("var", "let", "const")) {
            val c = fn("function o(){ $kw k = 5; function f(){ return k + 1 } }")
            assertEquals(listOf(Op.PUSH_INT, 6, Op.RETURN), c.code.toList().take(3), kw)
        }
    }

    @Test fun readsBeforeTheDeclarationRunDoNotFold() {
        val c = fn("function o(){ var r = g(); var k = 5; function g(){ return k } function f(){ return k } }")
        assertTrue(readsK(c), "k read in f stays a load: ${c.code.toList()}")
        // the earlier initialiser must not see k as 2: running it gives NaN
        val i = nested(compile("function o(){ var a = k + 1, k = 2; return a }"), "o")!!
        assertTrue(words(i, Op.ADD, Op.ADD_I))
    }

    @Test fun anyOtherWriteKeepsTheVariable() {
        for (body in listOf("k = 6", "k++", "k += 1", "for (k in {a:1});", "[k] = [1]", "var k = 7", "eval('k = 1')", "with ({}) { k = 1 }", "{ function k(){} }", "(function(){ k = 2 })()")) {
            val c = fn("function o(){ var k = 5; $body; function f(){ return k } }")
            assertTrue(readsK(c), "$body: ${c.code.toList()}")
        }
    }

    @Test fun parametersFunctionsAndDeclarationsNotAtTheTopKeepTheVariable() {
        assertTrue(readsK(fn("function o(k){ var k = 5; function f(){ return k } }")))
        assertTrue(readsK(fn("function o(){ var k = 5; function k(){}; function f(){ return k } }")))
        assertTrue(readsK(fn("function o(){ var r = Math.max(1); var k = 5; function f(){ return k } }")), "after a call")
        assertTrue(readsK(fn("function o(c){ if (c) { var k = 5; } function f(){ return k } }")), "in a block")
        assertTrue(readsK(fn("function o(){ for (var i = 0; i < 2; i++) { var k = 5; } function f(){ return k } }")), "in a loop")
        assertTrue(readsK(fn("function o(){ var k; function f(){ return k } }")), "no initialiser")
        assertTrue(readsK(fn("function o(){ var k = Math.PI; function f(){ return k } }")), "not a literal")
        assertTrue(readsK(fn("function o(){ var k = 'a' - 1 + x; function f(){ return k } }")))
    }

    @Test fun topLevelOnlyConstFolds() {
        // a classic script's var and let can be changed by other scripts (var is a property of the global object): only const folds there
        fun top(kw: String) = fn("$kw K = 5; function f(){ return K + 1 }")
        assertEquals(listOf(Op.PUSH_INT, 6, Op.RETURN), top("const").code.toList().take(3))
        assertTrue(words(top("var"), Op.LOAD_GLOBAL))
        assertTrue(words(top("let"), Op.LOAD_GLOBAL))
    }

    @Test fun directEvalAndWithInTheScopeStopFolding() {
        assertTrue(readsK(fn("function o(){ var k = 5; function f(){ return k } eval('1') }")))
        assertTrue(readsK(fn("function o(){ var k = 5; function f(){ return k } function w(){ eval('k = 2') } }")))
        assertTrue(readsK(fn("function o(){ var k = 5; function f(){ return k } with ({}) {} }")))
    }

    @Test fun theDeclarationItselfStillStoresTheValue() {
        // eval, debuggers and closures made before the statement see the same variable: the store stays
        val o = fn("function o(){ var k = 5; return function(){ return typeof eval } }", "o")
        assertTrue(words(o, Op.STORE_REG, Op.STORE_SCOPE))
    }

    // ---- switch jump tables

    @Test fun switchWithConstantLabelsUsesATable() {
        assertTrue(words(fn("function f(v){ switch (v) { case 1: return 1; case 'a': return 2; case 1 + 2: return 3 } }"), Op.SWITCH_TABLE))
        assertTrue(!words(fn("function f(v){ switch (v) { case 1: return 1; case 'a': return 2; case 1 + 2: return 3 } }"), Op.SEQ))
        // labels known only through an effectively constant variable also qualify
        assertTrue(words(fn("function o(){ var k = 5; function f(v){ switch (v) { case k: return 1; case k + 1: return 2; case 'x': return 3 } } }"), Op.SWITCH_TABLE))
        // a label that is evaluated at run time keeps the sequential tests (their order of evaluation is observable), and so do tiny switches
        assertTrue(!words(fn("function f(v, n){ switch (v) { case 1: return 1; case 'a': return 2; case n: return 3 } }"), Op.SWITCH_TABLE))
        assertTrue(!words(fn("function f(v){ switch (v) { case 1: return 1; case 2: return 2 } }"), Op.SWITCH_TABLE))
    }

    @Test fun switchTableMatchesLikeStrictEquality() {
        val t = SwitchTable(); t.default = 99
        t.targets[0.0] = 1; t.targets[5.0] = 2; t.targets["a"] = 3
        assertEquals(1, t.target(-0.0)); assertEquals(1, t.target(0.0)); assertEquals(2, t.target(5.0)); assertEquals(3, t.target("a"))
        assertEquals(99, t.target(Double.NaN)); assertEquals(99, t.target("5")); assertEquals(99, t.target(5L)); assertEquals(99, t.target(null)); assertEquals(99, t.target(true))
    }

    // ---- merged ops

    @Test fun peepholeMergesElementEqualityAndStoreLoad() {
        assertTrue(words(fn("function f(a){ return a[0] }"), Op.GET_ELEM_REG_I))
        assertTrue(words(fn("function f(a){ if (a === 5) return 1; return 2 }"), Op.JSEQ_F) && !words(fn("function f(a){ if (a === 5) return 1; return 2 }"), Op.SEQ))
        assertTrue(words(fn("function f(a, b){ do { a++ } while (a === b); return a }"), Op.JSEQ_T))
        assertTrue(words(fn("function f(g){ var a = g(); return a.x + a.y }"), Op.STORE_REG_KEEP))
    }
}
